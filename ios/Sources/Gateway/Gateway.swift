import Foundation
import NIOCore
import NIOPosix
import NIOHTTP1
import NIOFoundationCompat

/// 本地 OpenAI / Anthropic 兼容网关（127.0.0.1:18902 默认），SwiftNIO 实现。
public final class Gateway {
    public static let defaultPort = 18902
    public static let defaultProxy = ""

    let client: DiaClient
    let store: Store
    public let port: Int
    private let apiKey: String
    private var group: MultiThreadedEventLoopGroup?
    private var serverChannel: Channel?
    private var rrCursor = 0
    private let lock = NSLock()

    private var okCount = 0, failCount = 0
    private var lastError = ""

    public init(client: DiaClient, store: Store, port: Int, apiKey: String) {
        self.client = client
        self.store = store
        self.port = port
        self.apiKey = apiKey
    }

    public func start() throws {
        let group = MultiThreadedEventLoopGroup(numberOfThreads: 2)
        self.group = group
        let boot = ServerBootstrap(group: group)
            .serverChannelOption(ChannelOptions.backlog, value: 64)
            .serverChannelOption(ChannelOptions.socketOption(.so_reuseaddr), value: 1)
            .childChannelInitializer { [weak self] ch -> EventLoopFuture<Void> in
                ch.pipeline.configureHTTPServerPipeline().flatMap {
                    ch.pipeline.addHandler(GatewayHandler(gateway: self))
                }
            }
            .childChannelOption(ChannelOptions.socketOption(.so_reuseaddr), value: 1)
            .childChannelOption(ChannelOptions.maxMessagesPerRead, value: 16)
        self.serverChannel = try boot.bind(host: "0.0.0.0", port: port).wait()
        Lg.i("网关已启动 0.0.0.0:\(port)")
    }

    public func stop() {
        try? serverChannel?.close().wait()
        serverChannel = nil
        try? group?.syncShutdownGracefully()
        group = nil
    }

    public func statusJson() -> [String: Any] {
        lock.lock(); defer { lock.unlock() }
        return [
            "port": port, "ok": okCount, "fail": failCount, "last_error": lastError,
            "has_account": store.current() != nil, "poll": store.isPoll(),
            "models": DiaClient.modelIds
        ]
    }

    public func recordOk() { lock.lock(); okCount += 1; lock.unlock() }
    public func recordFail(_ e: String) { lock.lock(); failCount += 1; lastError = e; lock.unlock() }
    public func currentApiKey() -> String { apiKey }

    /// 账号轮询：开启时每次请求按顺序取下一个账号（跳过无凭据账号），否则用当前账号。
    public func pickAccount() -> Store.Account? {
        lock.lock()
        let accounts = store.list()
        if accounts.isEmpty { lock.unlock(); return nil }
        if !store.isPoll() { lock.unlock(); return store.current() }
        let usable = accounts.filter { !$0.token.isEmpty || !$0.refreshToken.isEmpty }
        if usable.isEmpty { lock.unlock(); return store.current() }
        let i = rrCursor % usable.count
        rrCursor = (i + 1) % usable.count
        lock.unlock()
        return usable[i]
    }
}

// MARK: - HTTP handler

private final class GatewayHandler: ChannelInboundHandler, @unchecked Sendable {
    typealias InboundIn = HTTPServerRequestPart
    typealias OutboundOut = HTTPServerResponsePart
    private weak var gateway: Gateway?
    private var pendingHead: HTTPRequestHead?
    private var bodyBuf: ByteBuffer?

    init(gateway: Gateway?) { self.gateway = gateway }

    func channelRead(context: ChannelHandlerContext, data: NIOAny) {
        let part = unwrapInboundIn(data)
        switch part {
        case .head(let head):
            pendingHead = head
            bodyBuf = context.channel.allocator.buffer(capacity: 0)
        case .body(let buf):
            var b = buf
            if let d = b.readData(length: b.readableBytes) { bodyBuf?.writeBytes(d) }
        case .end:
            guard let head = pendingHead, let gw = gateway else { return }
            let bodyData: Data = bodyBuf.flatMap { buf -> Data? in
                var b = buf
                return b.readData(length: b.readableBytes)
            } ?? Data()
            let headCopy = head
            pendingHead = nil
            bodyBuf = nil
            // 在后台线程处理（网络请求会阻塞）
            DispatchQueue.global().async {
                let (status, contentType, respBody) = GatewayHandler.route(head: headCopy, body: bodyData, gateway: gw)
                var hh = HTTPHeaders()
                hh.add(name: "Content-Type", value: contentType)
                hh.add(name: "Content-Length", value: String(respBody.count))
                let respHead = HTTPResponseHead(version: headCopy.version, status: HTTPResponseStatus(statusCode: status), headers: hh)
                context.eventLoop.execute {
                    context.write(NIOAny(HTTPServerResponsePart.head(respHead)), promise: nil)
                    var out = context.channel.allocator.buffer(capacity: respBody.count)
                    out.writeBytes(respBody)
                    context.write(NIOAny(HTTPServerResponsePart.body(.byteBuffer(out))), promise: nil)
                    context.writeAndFlush(NIOAny(HTTPServerResponsePart.end(nil))).whenComplete { _ in
                        context.close(promise: nil)
                    }
                }
            }
        }
    }

    static func route(head: HTTPRequestHead, body: Data, gateway gw: Gateway) -> (Int, String, Data) {
        let path = head.uri.components(separatedBy: "?")[0]
        let method = head.method.rawValue
        let apiKey = gw.currentApiKey()

        // 鉴权（空 = 不校验）
        if !apiKey.isEmpty {
            let xk = head.headers["x-api-key"].first?.trimmingCharacters(in: .whitespaces) ?? ""
            let auth = head.headers["authorization"].first ?? ""
            let ok = xk == apiKey || auth == "Bearer \(apiKey)" || auth == apiKey
            if !ok { return json(401, ["error": ["message": "invalid api key"]]) }
        }

        if method == "GET" && path == "/__status" {
            return json(200, gw.statusJson())
        }
        if method == "GET" && (path == "/v1/models" || path == "/models") {
            let data = DiaClient.modelIds.map { ["id": $0, "object": "model", "created": 0, "owned_by": "dia"] as [String: Any] }
            return json(200, ["object": "list", "data": data])
        }
        if method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions") {
            return handleOpenAi(body: body, gateway: gw)
        }
        if method == "POST" && (path == "/v1/messages" || path == "/messages") {
            return handleAnthropic(body: body, gateway: gw)
        }
        return json(404, ["error": ["message": "not found"]])
    }

    // ---- OpenAI ----
    static func handleOpenAi(body: Data, gateway gw: Gateway) -> (Int, String, Data) {
        guard let req = try? JSONSerialization.jsonObject(with: body) as? [String: Any] else {
            return json(400, ["error": ["message": "bad json"]])
        }
        let model = normalizeModel(req["model"] as? String)
        let stream = (req["stream"] as? Bool) ?? false
        guard let acc = gw.pickAccount() else {
            return json(502, ["error": ["message": "还没有账号，请先登录"]] )
        }
        do {
            let converted = openaiToAnthropic(req["messages"] as? [[String: Any]] ?? [])
            var payload = try buildPayload(model: model, converted: converted, req: req, acc: acc)
            payload["messages"] = ensureEndsWithUser(repairToolPairs(converted.messages))
            let cr = try gw.client.openChat(acc, payload: payload)
            let events = DiaClient.decryptEvents(cr)
            gw.recordOk()
            let id = "chatcmpl-" + Store.randomHex(8)
            let created = Int(Date().timeIntervalSince1970)
            if !stream {
                var text = "", finish = "stop"
                for ev in events {
                    guard let d = try? JSONSerialization.jsonObject(with: Data(ev.json.utf8)) as? [String: Any] else { continue }
                    if ev.event == "content_block_delta", let delta = d["delta"] as? [String: Any], (delta["type"] as? String) == "text_delta" {
                        text += delta["text"] as? String ?? ""
                    }
                    if ev.event == "message_delta", let delta = d["delta"] as? [String: Any], let sr = delta["stop_reason"] as? String {
                        finish = sr == "tool_use" ? "tool_calls" : "stop"
                    }
                }
                return json(200, [
                    "id": id, "object": "chat.completion", "created": created, "model": model,
                    "choices": [["index": 0, "message": ["role": "assistant", "content": text], "finish_reason": finish]]
                ])
            }
            var out = ""
            func chunk(_ delta: [String: Any], _ finish: Any) {
                let o: [String: Any] = ["id": id, "object": "chat.completion.chunk", "created": created, "model": model,
                                        "choices": [["index": 0, "delta": delta, "finish_reason": finish]]]
                if let d = try? JSONSerialization.data(withJSONObject: o), let s = String(data: d, encoding: .utf8) {
                    out += "data: " + s + "\n\n"
                }
            }
            chunk(["role": "assistant"], NSNull())
            var finished = false
            for ev in events {
                guard let d = try? JSONSerialization.jsonObject(with: Data(ev.json.utf8)) as? [String: Any] else { continue }
                if ev.event == "content_block_delta", let delta = d["delta"] as? [String: Any], (delta["type"] as? String) == "text_delta" {
                    if let t = delta["text"] as? String, !t.isEmpty { chunk(["content": t], NSNull()) }
                } else if ev.event == "message_delta", let delta = d["delta"] as? [String: Any], let sr = delta["stop_reason"] as? String {
                    chunk([:], sr == "tool_use" ? "tool_calls" : "stop")
                    finished = true
                }
            }
            if !finished { chunk([:], "stop") }
            out += "data: [DONE]\n\n"
            return (200, "text/event-stream; charset=utf-8", Data(out.utf8))
        } catch let e as DiaClient.DiaException {
            gw.recordFail(e.message)
            Lg.w("OpenAI 请求失败 [\(model)]: \(e.message)")
            return json(502, ["error": ["message": e.message]])
        } catch {
            let msg = error.localizedDescription
            gw.recordFail(msg)
            Lg.w("OpenAI 请求失败 [\(model)]: \(msg)")
            return json(502, ["error": ["message": msg]])
        }
    }

    // ---- Anthropic ----
    static func handleAnthropic(body: Data, gateway gw: Gateway) -> (Int, String, Data) {
        guard let req = try? JSONSerialization.jsonObject(with: body) as? [String: Any] else {
            return json(400, ["type": "error", "error": ["type": "api_error", "message": "bad json"]])
        }
        let model = normalizeModel(req["model"] as? String)
        let stream = (req["stream"] as? Bool) ?? true
        guard let acc = gw.pickAccount() else {
            return json(502, ["type": "error", "error": ["type": "api_error", "message": "还没有账号，请先登录"]])
        }
        do {
            let st = sanitizeTools(req["tools"] as? [[String: Any]], toolChoice: req["tool_choice"])
            var payload: [String: Any] = [
                "model": model,
                "max_tokens": min((req["max_tokens"] as? Int) ?? 32000, DiaClient.modelOutput[model] ?? 32000),
                "stream": true,
                "messages": ensureEndsWithUser(repairToolPairs(req["messages"] as? [[String: Any]] ?? [])),
                "thinking": req["thinking"] as? [String: Any] ?? ["type": "adaptive", "display": "summarized"],
                "output_config": req["output_config"] as? [String: Any] ?? ["effort": "medium"],
                "metadata": req["metadata"] as? [String: Any] ?? metadataFor(acc, Store.randomUuidUpper()),
                "anthropic_version": "vertex-2023-10-16",
                "feature": "clia", "sub_feature": "chat", "qos": "user_blocking"
            ]
            if let sys = req["system"] { payload["system"] = sys }
            if let t = req["stop_sequences"] { payload["stop_sequences"] = t }
            if let t = (req["temperature"] as? NSNumber)?.doubleValue { payload["temperature"] = clampTemperature(t) }
            if let ts = st.tools { payload["tools"] = ts }
            if let tc = st.toolChoice { payload["tool_choice"] = tc }
            // 去掉 nil 值不需要：字典不会存 nil

            let cr = try gw.client.openChat(acc, payload: payload)
            let events = DiaClient.decryptEvents(cr)
            gw.recordOk()

            if !stream {
                var blocks: [Int: [String: Any]] = [:]
                var message: [String: Any] = [
                    "id": "msg_" + Store.randomHex(8), "type": "message", "role": "assistant", "model": model,
                    "content": [[String: Any]](), "stop_reason": "end_turn", "stop_sequence": NSNull(),
                    "usage": ["input_tokens": 0, "output_tokens": 0]
                ]
                for ev in events {
                    guard let d = try? JSONSerialization.jsonObject(with: Data(ev.json.utf8)) as? [String: Any] else { continue }
                    switch ev.event {
                    case "message_start":
                        if let m = d["message"] as? [String: Any] {
                            if let id = m["id"] as? String { message["id"] = id }
                            if let u = m["usage"] as? [String: Any] { message["usage"] = u }
                        }
                    case "content_block_start":
                        if let idx = d["index"] as? Int, let cb = d["content_block"] as? [String: Any] { blocks[idx] = cb }
                    case "content_block_delta":
                        guard let idx = d["index"] as? Int, let b = blocks[idx], let dl = d["delta"] as? [String: Any] else { continue }
                        var nb = b
                        let type = dl["type"] as? String ?? ""
                        if type == "text_delta" { nb["text"] = (b["text"] as? String ?? "") + (dl["text"] as? String ?? "") }
                        else if type == "thinking_delta" { nb["thinking"] = (b["thinking"] as? String ?? "") + (dl["thinking"] as? String ?? "") }
                        else if type == "signature_delta" { nb["signature"] = (b["signature"] as? String ?? "") + (dl["signature"] as? String ?? "") }
                        else if type == "input_json_delta" { nb["__json"] = (b["__json"] as? String ?? "") + (dl["partial_json"] as? String ?? "") }
                        blocks[idx] = nb
                    case "content_block_stop":
                        guard let idx = d["index"] as? Int, var b = blocks[idx] else { continue }
                        if (b["type"] as? String) == "tool_use" {
                            if let js = b["__json"] as? String, let inp = try? JSONSerialization.jsonObject(with: Data(js.utf8)) {
                                b["input"] = inp
                            }
                            b.removeValue(forKey: "__json")
                            blocks[idx] = b
                        }
                    case "message_delta":
                        if let dl = d["delta"] as? [String: Any], let sr = dl["stop_reason"] as? String { message["stop_reason"] = sr }
                        if let u = d["usage"] as? [String: Any] {
                            var cur = message["usage"] as? [String: Any] ?? [:]
                            for (k, v) in u { cur[k] = v }
                            message["usage"] = cur
                        }
                    default: break
                    }
                }
                message["content"] = blocks.keys.sorted().compactMap { blocks[$0] }
                return json(200, message)
            }
            var out = ""
            for ev in events where ev.event != "safety_check_result" && ev.event != "session_metadata" {
                out += "event: \(ev.event)\ndata: \(ev.json)\n\n"
            }
            return (200, "text/event-stream; charset=utf-8", Data(out.utf8))
        } catch let e as DiaClient.DiaException {
            gw.recordFail(e.message)
            Lg.w("Anthropic 请求失败 [\(model)]: \(e.message)")
            return json(502, ["type": "error", "error": ["type": "api_error", "message": e.message]])
        } catch {
            let msg = error.localizedDescription
            gw.recordFail(msg)
            Lg.w("Anthropic 请求失败 [\(model)]: \(msg)")
            return json(502, ["type": "error", "error": ["type": "api_error", "message": msg]])
        }
    }

    // MARK: - helpers

    static func json(_ status: Int, _ obj: Any) -> (Int, String, Data) {
        let d = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data("{}".utf8)
        return (status, "application/json; charset=utf-8", d)
    }

    static func normalizeModel(_ model: String?) -> String {
        var m = (model ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if m.hasPrefix("dia/") { m = String(m.dropFirst(4)) }
        return DiaClient.modelIds.contains(m) ? m : "claude-opus-5-5"
    }

    static func metadataFor(_ acc: Store.Account, _ sessionId: String) -> [String: Any] {
        let uid: [String: Any] = ["device_id": acc.telemetryId, "account_uuid": "", "session_id": sessionId]
        if let d = try? JSONSerialization.data(withJSONObject: uid), let s = String(data: d, encoding: .utf8) {
            return ["user_id": s]
        }
        return ["user_id": ""]
    }

    static func clampTemperature(_ t: Double) -> Double { max(0, min(1, t)) }

    struct Converted { var system: String?; var messages: [[String: Any]] }

    static func openaiToAnthropic(_ messages: [[String: Any]]) -> Converted {
        var systemParts: [String] = []
        var out: [[String: Any]] = []
        for m in messages {
            let role = m["role"] as? String ?? ""
            let content = m["content"]
            if role == "system" || role == "developer" {
                if let s = content as? String { systemParts.append(s) }
                else if let arr = content as? [[String: Any]] { systemParts.append(arr.compactMap { $0["text"] as? String }.joined(separator: "\n")) }
                continue
            }
            if role == "user" {
                if let s = content as? String { out.append(["role": "user", "content": s]) }
                else if let arr = content as? [[String: Any]] {
                    let blocks: [[String: Any]] = arr.map { b in
                        let type = b["type"] as? String ?? ""
                        if type == "text" { return ["type": "text", "text": b["text"] as? String ?? ""] }
                        if type == "image_url" {
                            let url = ((b["image_url"] as? [String: Any])?["url"] as? String) ?? ""
                            return ["type": "image", "source": ["type": "url", "url": url]]
                        }
                        return b
                    }
                    out.append(["role": "user", "content": blocks])
                } else { out.append(["role": "user", "content": String(describing: content ?? "")]) }
            } else if role == "assistant" {
                var blocks: [[String: Any]] = []
                if let s = content as? String, !s.isEmpty { blocks.append(["type": "text", "text": s]) }
                else if let arr = content as? [[String: Any]] { blocks.append(contentsOf: arr) }
                if let tcs = m["tool_calls"] as? [[String: Any]] {
                    for tc in tcs {
                        let fn = tc["function"] as? [String: Any] ?? [:]
                        var input: Any = [String: Any]()
                        if let args = fn["arguments"] as? String, let d = args.data(using: .utf8),
                           let parsed = try? JSONSerialization.jsonObject(with: d) { input = parsed }
                        blocks.append([
                            "type": "tool_use", "id": (tc["id"] as? String) ?? ("toolu_" + Store.randomHex(8)),
                            "name": fn["name"] as? String ?? "", "input": input
                        ])
                    }
                }
                if blocks.isEmpty { blocks.append(["type": "text", "text": ""]) }
                out.append(["role": "assistant", "content": blocks])
            } else if role == "tool" {
                let block: [String: Any] = [
                    "type": "tool_result", "tool_use_id": m["tool_call_id"] as? String ?? "",
                    "content": (content as? String) ?? String(describing: content ?? "")
                ]
                if var last = out.last, (last["role"] as? String) == "user", var arr = last["content"] as? [[String: Any]],
                   arr.allSatisfy({ ($0["type"] as? String) == "tool_result" }) {
                    arr.append(block)
                    last["content"] = arr
                    out[out.count - 1] = last
                } else {
                    out.append(["role": "user", "content": [block]])
                }
            }
        }
        return Converted(system: systemParts.isEmpty ? nil : systemParts.joined(separator: "\n\n"), messages: out)
    }

    static func openaiToolsToAnthropic(_ tools: [[String: Any]]?) -> [[String: Any]]? {
        guard let tools = tools else { return nil }
        var out: [[String: Any]] = []
        for t in tools {
            let fn = t["function"] as? [String: Any]
            let name = (fn?["name"] as? String) ?? (t["name"] as? String) ?? ""
            if name.isEmpty { continue }
            let desc = (fn?["description"] as? String) ?? (t["description"] as? String) ?? ""
            let schema = (fn?["parameters"]) ?? t["input_schema"] ?? ["type": "object", "properties": [String: Any]()]
            out.append(["name": name, "description": desc, "input_schema": schema])
        }
        return out
    }

    static let allowedTools: Set<String> = [
        "AskUserQuestion", "Bash", "Edit", "Glob", "Grep", "PowerShell", "Read", "Skill", "Task",
        "TodoWrite", "ToolSearch", "Write", "DeferredToolPlaceholder",
        "mcp__dia-tools__fetch_web_content", "mcp__dia-tools__lookup_person", "mcp__dia-tools__open_tabs",
        "mcp__dia-tools__read_chat", "mcp__dia-tools__read_tabs", "mcp__dia-tools__search_chats",
        "mcp__dia-tools__search_dia_product_knowledge", "mcp__dia-tools__search_history",
        "mcp__dia-tools__search_web", "mcp__dia-tools__upload_artifact"
    ]

    static func sanitizeTools(_ tools: [[String: Any]]?, toolChoice: Any?) -> (tools: [[String: Any]]?, toolChoice: Any?) {
        if isToolChoiceNone(toolChoice) { return (nil, nil) }
        guard let tools = tools else { return (nil, toolChoice) }
        var kept: [[String: Any]] = []
        for t in tools {
            let name = t["name"] as? String ?? ""
            if allowedTools.contains(name) { kept.append(t) }
            else { Lg.w("dropped unsupported tool: \(name)") }
        }
        if kept.isEmpty { return (nil, nil) }
        var tc = toolChoice
        if let s = tc as? String {
            if s == "auto" || s == "none" { tc = nil }
            else if s == "required" { tc = ["type": "any"] }
        } else if let o = tc as? [String: Any], (o["type"] as? String) == "tool" {
            let name = o["name"] as? String ?? ""
            if !kept.contains(where: { ($0["name"] as? String) == name }) { tc = nil }
        }
        return (kept, tc)
    }

    static func isToolChoiceNone(_ tc: Any?) -> Bool {
        if let s = tc as? String { return s == "none" }
        if let o = tc as? [String: Any] { return (o["type"] as? String) == "none" }
        return false
    }

    static func hasToolResult(_ blocks: [[String: Any]]?) -> Bool {
        blocks?.contains { ($0["type"] as? String) == "tool_result" } ?? false
    }

    /// 修 tool_use / tool_result 配对：孤儿 tool_result 丢掉，缺结果的 tool_use 补错误结果。
    static func repairToolPairs(_ messages: [[String: Any]]) -> [[String: Any]] {
        var list = messages
        var out: [[String: Any]] = []
        var i = 0
        while i < list.count {
            let msg = list[i]
            guard let blocks = msg["content"] as? [[String: Any]] else { out.append(msg); i += 1; continue }
            let role = msg["role"] as? String ?? ""
            if role == "assistant" {
                out.append(msg)
                let toolUses = blocks.filter { ($0["type"] as? String) == "tool_use" }
                if toolUses.isEmpty { i += 1; continue }
                let next = i + 1 < list.count ? list[i + 1] : nil
                let nextBlocks = (next?["content"] as? [[String: Any]]) ?? []
                let answered = Set(nextBlocks.filter { ($0["type"] as? String) == "tool_result" }.map { $0["tool_use_id"] as? String ?? "" })
                let missing = toolUses.filter { !answered.contains($0["id"] as? String ?? "") }
                if missing.isEmpty { i += 1; continue }
                let patch: [[String: Any]] = missing.map {
                    ["type": "tool_result", "tool_use_id": $0["id"] as? String ?? "", "content": "(没有拿到这个工具的返回)", "is_error": true]
                }
                if let n = next, (n["role"] as? String) == "user", hasToolResult(nextBlocks) {
                    var nm = n
                    nm["content"] = nextBlocks + patch
                    list[i + 1] = nm
                } else {
                    list.insert(["role": "user", "content": patch], at: i + 1)
                }
                i += 1
                continue
            }
            if role == "user" && hasToolResult(blocks) {
                let prev = out.last
                let prevIds = Set(((prev?["content"] as? [[String: Any]]) ?? []).filter { ($0["type"] as? String) == "tool_use" }.map { $0["id"] as? String ?? "" })
                let kept = blocks.filter { b in
                    if (b["type"] as? String) == "tool_result" { return prevIds.contains(b["tool_use_id"] as? String ?? "") }
                    return true
                }
                if kept.isEmpty { i += 1; continue }
                var nm = msg
                nm["content"] = kept
                out.append(nm)
                i += 1
                continue
            }
            out.append(msg)
            i += 1
        }
        return out
    }

    /// 上游 claude-opus-4-6 等不支持 assistant 预填充：消息必须以 user 结尾。
    static func ensureEndsWithUser(_ messages: [[String: Any]]) -> [[String: Any]] {
        guard let last = messages.last, (last["role"] as? String) == "assistant" else { return messages }
        return messages + [["role": "user", "content": "继续"]]
    }

    static func buildPayload(model: String, converted: Converted, req: [String: Any], acc: Store.Account) throws -> [String: Any] {
        var payload: [String: Any] = [
            "model": model, "stream": true,
            "thinking": ["type": "adaptive", "display": "summarized"],
            "output_config": ["effort": "medium"],
            "metadata": metadataFor(acc, Store.randomUuidUpper()),
            "anthropic_version": "vertex-2023-10-16",
            "feature": "clia", "sub_feature": "chat", "qos": "user_blocking"
        ]
        let maxOut = DiaClient.modelOutput[model] ?? 32000
        let reqMax = (req["max_tokens"] as? Int) ?? 0
        payload["max_tokens"] = min(reqMax > 0 ? reqMax : maxOut, maxOut)
        if let sys = converted.system { payload["system"] = sys }
        if let t = (req["temperature"] as? NSNumber)?.doubleValue { payload["temperature"] = clampTemperature(t) }
        if let stop = req["stop"] { payload["stop_sequences"] = stop }
        let reqTc = req["tool_choice"]
        if !isToolChoiceNone(reqTc), let tools = req["tools"] as? [[String: Any]] {
            let st = sanitizeTools(openaiToolsToAnthropic(tools), toolChoice: reqTc)
            if let kt = st.tools { payload["tools"] = kt }
            if let tc = st.toolChoice { payload["tool_choice"] = tc }
        }
        return payload
    }
}
