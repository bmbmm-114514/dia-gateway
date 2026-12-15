import Foundation
import CryptoKit

/// Dia 协议客户端：账号域 + key-exchange + /claude/messages（Watchtower 加解密）。
public final class DiaClient {
    public static let accountHost = "account.diabrowser.engineering"
    public static let aiHost = "ai-service.diabrowser.engineering"
    public static let chatPath = "/claude/messages"
    public static let keyPath = "/key-exchange"

    public static let clientVersion = "Dia Windows 1.10.1 (2)"
    public static let ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
    public static let anthropicVersion = "2023-06-01"
    public static let anthropicBeta = "claude-code-20250219,interleaved-thinking-2025-05-14,web-search-2025-03-05,thinking-token-count-2026-05-13,tool-search-tool-2025-10-19,effort-2025-11-24"

    public static let modelIds = [
        "claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-6",
        "claude-sonnet-5-5", "claude-sonnet-5", "claude-haiku-5-5"
    ]
    public static let modelOutput: [String: Int] = [
        "claude-opus-5-5": 32000, "claude-opus-5": 32000, "claude-opus-4-8": 32000, "claude-opus-4-6": 32000,
        "claude-sonnet-5-5": 16384, "claude-sonnet-5": 16384, "claude-haiku-5-5": 8192
    ]

    public static let timeoutMs = 120000

    public struct DiaException: Error, LocalizedError {
        public let message: String
        public let status: Int
        public init(_ msg: String, status: Int = 0) { self.message = msg; self.status = status }
        public var errorDescription: String? { message }
    }

    private let store: Store?
    public let proxy: String
    private var cookies: [String: String] = [:]   // host -> "k=v; ..."
    private let lock = NSLock()

    private struct SessionKey {
        let key: Data
        let kms: String
        let at: Date
    }
    private var sessions: [String: SessionKey] = [:]

    public init(store: Store?, proxy: String) {
        self.store = store
        self.proxy = RawHttp.normalizeProxy(proxy)
    }

    // ---------------- cookie jar ----------------
    private func storeCookies(_ host: String, _ r: RawHttp.Response) {
        lock.lock(); defer { lock.unlock() }
        var kv: [String: String] = [:]
        if let cur = cookies[host] {
            for part in cur.components(separatedBy: "; ") {
                if let i = part.firstIndex(of: "=") {
                    kv[String(part[..<i])] = String(part[part.index(after: i)...])
                }
            }
        }
        for sc in r.setCookie {
            let first = sc.components(separatedBy: ";").first?.trimmingCharacters(in: .whitespaces) ?? ""
            if let i = first.firstIndex(of: "=") {
                kv[String(first[..<i])] = String(first[first.index(after: i)...])
            }
        }
        cookies[host] = kv.map { "\($0.key)=\($0.value)" }.joined(separator: "; ")
    }

    private func cookieHeader(_ host: String) -> String? {
        lock.lock(); defer { lock.unlock() }
        return cookies[host]
    }

    private func ensureCf(_ host: String, auth: String? = nil, deviceHeader: String? = nil) throws {
        if cookieHeader(host) != nil { return }
        var h: [String: String] = ["User-Agent": DiaClient.ua, "Accept": "*/*"]
        if let a = auth { h["Authorization"] = a }
        if let d = deviceHeader { h["X-Dia-Device-Id"] = d }
        let r = try RawHttp.request(proxyUrl: proxy, host: host, method: "GET", path: "/health", headers: h, body: nil, timeoutMs: 30000)
        storeCookies(host, r)
    }

    private func baseHeaders(token: String?, dev: Device?) -> [String: String] {
        var h: [String: String] = [
            "User-Agent": DiaClient.ua,
            "X-Client-Version": DiaClient.clientVersion,
            "Sec-Fetch-Site": "none", "Sec-Fetch-Mode": "no-cors", "Sec-Fetch-Dest": "empty",
            "Priority": "u=4, i"
        ]
        if let d = dev { h["X-Dia-Device-Id"] = d.signedHeader() }
        if let t = token, !t.isEmpty { h["Authorization"] = "Bearer " + t }
        return h
    }

    private func accountCall(_ method: String, _ path: String, token: String?, dev: Device?, body: [String: Any]?) throws -> RawHttp.Response {
        var h = baseHeaders(token: token, dev: dev)
        h["Content-Type"] = "application/json"
        let b = body.flatMap { try? JSONSerialization.data(withJSONObject: $0) }
        let r = try RawHttp.request(proxyUrl: proxy, host: DiaClient.accountHost, method: method, path: path, headers: h, body: b, timeoutMs: DiaClient.timeoutMs)
        storeCookies(DiaClient.accountHost, r)
        return r
    }

    // ---------------- token ----------------
    public func ensureToken(_ acc: Store.Account) throws -> String {
        let exp = Store.expFromToken(acc.token)
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        if acc.token.isEmpty || now > exp - 5 * 60 * 1000 {
            try refresh(acc)
        }
        return acc.token
    }

    public func refresh(_ acc: Store.Account) throws {
        lock.lock(); defer { lock.unlock() }
        if acc.refreshToken.isEmpty { throw DiaException("没有 refreshToken，无法续期", status: 401) }
        let dev = acc.device()
        let blob = dev.signedBlob()
        try ensureCf(DiaClient.accountHost, auth: "Bearer " + acc.token, deviceHeader: "\(acc.uuid):\(blob)")
        var h = baseHeaders(token: acc.token, dev: dev)
        h["Content-Type"] = "application/json"
        if let ck = cookieHeader(DiaClient.accountHost) { h["Cookie"] = ck }
        let body: [String: Any] = ["refreshToken": acc.refreshToken, "deviceId": acc.uuid, "deviceSignature": blob]
        let b = try JSONSerialization.data(withJSONObject: body)
        let r = try RawHttp.request(proxyUrl: proxy, host: DiaClient.accountHost, method: "POST", path: "/signin/refreshToken", headers: h, body: b, timeoutMs: DiaClient.timeoutMs)
        storeCookies(DiaClient.accountHost, r)
        if r.status != 200 { throw DiaException("refreshToken HTTP \(r.status): \(r.text().prefix(200))", status: r.status) }
        let j = r.json()
        let res = (j["result"] as? [String: Any]) ?? j
        guard let tok = res["token"] as? String, !tok.isEmpty else { throw DiaException("refreshToken 响应里没有 token") }
        acc.token = tok
        if let rt = res["refreshToken"] as? String, !rt.isEmpty { acc.refreshToken = rt }
        if let uid = res["userID"] as? String { acc.userID = uid }
        if acc.email.isEmpty { acc.email = Store.emailFromToken(tok) }
        store?.update(acc)
        sessions.removeValue(forKey: acc.uuid)
        Lg.i("token 已续期 \(acc.email.isEmpty ? acc.uuid : acc.email)")
    }

    // ---------------- key exchange ----------------
    public static func sha256(_ d: Data) -> Data { Data(SHA256.hash(data: d)) }

    private func ensureSessionKey(_ acc: Store.Account) throws -> SessionKey {
        let tok = try ensureToken(acc)
        lock.lock()
        if let cached = sessions[acc.uuid], Date().timeIntervalSince(cached.at) < 20 * 60, !cached.kms.isEmpty {
            lock.unlock(); return cached
        }
        lock.unlock()

        // P-256 ECDH：生成临时密钥，导出 65 字节未压缩公钥
        let priv = P256.KeyAgreement.PrivateKey()
        let pub65 = priv.publicKey.x963Representation
        let pubB64 = pub65.base64EncodedString()

        let dev = acc.device()
        try ensureCf(DiaClient.aiHost, auth: "Bearer " + tok, deviceHeader: dev.signedHeader())
        var h = baseHeaders(token: tok, dev: dev)
        h["Content-Type"] = "application/json"
        if let ck = cookieHeader(DiaClient.aiHost) { h["Cookie"] = ck }
        let b = try JSONSerialization.data(withJSONObject: ["clientPublicKey": pubB64])
        let r = try RawHttp.request(proxyUrl: proxy, host: DiaClient.aiHost, method: "POST", path: DiaClient.keyPath, headers: h, body: b, timeoutMs: DiaClient.timeoutMs)
        storeCookies(DiaClient.aiHost, r)
        if r.status != 200 { throw DiaException("key-exchange HTTP \(r.status): \(r.text().prefix(200))", status: r.status) }
        let kx = r.json()
        guard let spB64 = kx["serverEphemeralPublicKey"] as? String, var sp = Data(base64Encoded: spB64) else {
            throw DiaException("key-exchange 没有 serverEphemeralPublicKey")
        }
        if sp.count == 64 { sp = Data([0x04]) + sp }
        guard sp.count == 65, sp.first == 0x04 else { throw DiaException("bad server ephemeral key length \(sp.count)") }
        let serverPub: P256.KeyAgreement.PublicKey
        do { serverPub = try P256.KeyAgreement.PublicKey(x963Representation: sp) }
        catch { throw DiaException("解析 serverEphemeralPublicKey 失败: \(error)") }
        let shared = try priv.sharedSecretFromKeyAgreement(with: serverPub)
        let sharedData = shared.withUnsafeBytes { Data($0) }
        let key = DiaClient.sha256(sharedData)
        let s = SessionKey(key: key, kms: kx["encryptedSharedSecret"] as? String ?? "", at: Date())
        lock.lock(); sessions[acc.uuid] = s; lock.unlock()
        return s
    }

    // ---------------- chat ----------------
    public struct ChatResult {
        public let key: Data
        public let ctx: Data
        public let response: RawHttp.Response
    }

    public struct SseEvent {
        public let event: String
        public let json: String
    }

    public func openChat(_ acc: Store.Account, payload: [String: Any]) throws -> ChatResult {
        let tok = try ensureToken(acc)
        let s = try ensureSessionKey(acc)
        let ctx = Watchtower.randomCtx()
        let plain = try JSONSerialization.data(withJSONObject: payload)
        let wire = try Watchtower.sealBody(plaintext: plain, key: s.key, ctx: ctx, path: DiaClient.chatPath)

        let dev = acc.device()
        var h: [String: String] = [
            "Content-Type": "application/octet-stream",
            "Authorization": "Bearer " + tok,
            "User-Agent": DiaClient.ua,
            "X-Client-Version": DiaClient.clientVersion,
            "Anthropic-Version": DiaClient.anthropicVersion,
            "Anthropic-Beta": DiaClient.anthropicBeta,
            "x-bcny-message-id": Store.randomUuidUpper(),
            "x-bcny-session-id": Store.randomUuidUpper(),
            "x-bcny-dlp-resource-reporting": "1",
            "x-bcny-dlp-resource-reporting-version": "2",
            "x-bcny-encryption-context": Watchtower.contextHeader(ctx),
            "x-server-data-encrypted": s.kms,
            "X-Dia-Device-Id": dev.signedHeader(),
            "sec-fetch-site": "none", "sec-fetch-mode": "no-cors", "sec-fetch-dest": "empty",
            "priority": "u=4, i",
            "Accept": "*/*"
        ]
        let tr = Store.randomHex(16)
        h["traceparent"] = "00-\(tr)-\(tr.prefix(16))-01"
        if let ck = cookieHeader(DiaClient.aiHost) { h["Cookie"] = ck }

        let r = try RawHttp.request(proxyUrl: proxy, host: DiaClient.aiHost, method: "POST", path: DiaClient.chatPath, headers: h, body: wire, timeoutMs: DiaClient.timeoutMs)
        storeCookies(DiaClient.aiHost, r)
        if r.status != 200 {
            var text = r.text()
            let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.hasPrefix("{"), !trimmed.hasPrefix("["), let rr = Data(base64Encoded: trimmed), rr.count > Watchtower.nonceLen + Watchtower.tagLen {
                let nonce = rr.prefix(Watchtower.nonceLen)
                let sealed = rr.dropFirst(Watchtower.nonceLen)
                var decoded = false
                for sse in [false, true] {
                    for seq in [UInt64(0), UInt64(1)] where !decoded {
                        do {
                            let aad = Watchtower.respAad(ctx: ctx, path: DiaClient.chatPath, seq: seq, status: String(r.status), event: "body", sse: sse)
                            let pt = try Watchtower.open(key: s.key, nonce: Data(nonce), sealed: Data(sealed), aad: aad)
                            text = String(data: pt, encoding: .utf8) ?? text
                            decoded = true
                        } catch {}
                    }
                    if decoded { break }
                }
            }
            throw DiaException("dia HTTP \(r.status): \(text.prefix(400))", status: r.status)
        }
        return ChatResult(key: s.key, ctx: ctx, response: r)
    }

    /// 解析并解密 SSE 响应体（非流式时也是完整 SSE 文本）。
    public static func decryptEvents(_ cr: ChatResult) -> [SseEvent] {
        var out: [SseEvent] = []
        let text = cr.response.text()
        let frames = text.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n\n")
        var seq: UInt64 = 0
        var lastEvent = ""
        for frame in frames where !frame.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            var event = lastEvent
            var data = ""
            lastEvent = ""
            for line in frame.components(separatedBy: "\n") {
                if line.hasPrefix("event:") {
                    event = String(line.dropFirst(6)).trimmingCharacters(in: .whitespaces)
                    lastEvent = event
                } else if line.hasPrefix("data:") {
                    data += String(line.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                }
            }
            if data.isEmpty || data == "[DONE]" { continue }
            defer { seq += 1 }
            guard let raw = Data(base64Encoded: data), raw.count >= Watchtower.nonceLen + Watchtower.tagLen else { continue }
            let nonce = Data(raw.prefix(Watchtower.nonceLen))
            let sealed = Data(raw.dropFirst(Watchtower.nonceLen))
            let evName = event.isEmpty ? "message" : event
            let aad = Watchtower.respAad(ctx: cr.ctx, path: DiaClient.chatPath, seq: seq, status: "200", event: evName)
            if let pt = try? Watchtower.open(key: cr.key, nonce: nonce, sealed: sealed, aad: aad),
               let s = String(data: pt, encoding: .utf8) {
                out.append(SseEvent(event: evName, json: s))
            }
        }
        return out
    }

    // ---------------- login ----------------
    public struct LoginBegin {
        public let email: String
        public let state: String
        public let redirectUrl: String
    }

    private static func queryParam(_ query: String, _ name: String) -> String? {
        for p in query.components(separatedBy: "&") {
            if let i = p.firstIndex(of: "=") {
                let k = String(p[..<i])
                if k == name {
                    return String(p[p.index(after: i)...]).removingPercentEncoding ?? String(p[p.index(after: i)...])
                }
            }
        }
        return nil
    }

    public static func stateFromRedirect(_ url: String) -> String {
        guard let comp = URLComponents(string: url), let q = comp.percentEncodedQuery else { return "" }
        if let st = queryParam(q, "state"), !st.isEmpty { return st }
        if let cont = queryParam(q, "continue"), let qi = cont.firstIndex(of: "?") {
            return queryParam(String(cont[cont.index(after: qi)...]), "state") ?? ""
        }
        return ""
    }

    public func loginBegin(_ email: String) throws -> LoginBegin {
        let em = email.trimmingCharacters(in: .whitespacesAndNewlines)
        if !em.contains("@") { throw DiaException("需要一个邮箱") }
        try ensureCf(DiaClient.accountHost)
        let r = try accountCall("POST", "/signin/method?embed_flow=true&rebrand=true", token: nil, dev: nil, body: ["email": em])
        if r.status != 200 { throw DiaException("signin/method HTTP \(r.status): \(r.text().prefix(200))", status: r.status) }
        let j = r.json()
        let res = (j["result"] as? [String: Any]) ?? j
        if let methods = res["methods"] as? [[String: Any]] {
            for m in methods {
                if let sso = m["sso"] as? [String: Any], let url = sso["redirectUrl"] as? String, !url.isEmpty {
                    return LoginBegin(email: em, state: DiaClient.stateFromRedirect(url), redirectUrl: url)
                }
            }
        }
        throw DiaException("这个邮箱没有返回 SSO 跳转地址（账号未开通 Dia？）")
    }

    public static func parseCallback(_ raw: String, fallbackState: String) -> (code: String, state: String) {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        var code = "", state = fallbackState
        if text.isEmpty { return ("", state) }
        if text.contains("://") {
            if let comp = URLComponents(string: text), let q = comp.percentEncodedQuery {
                if let c = queryParam(q, "code"), !c.isEmpty { code = c.trimmingCharacters(in: .whitespaces) }
                if let s = queryParam(q, "state"), !s.isEmpty { state = s.trimmingCharacters(in: .whitespaces) }
            }
        } else if text.contains("code=") {
            let q = text.hasPrefix("?") ? String(text.dropFirst()) : text
            if let c = queryParam(q, "code"), !c.isEmpty { code = c.trimmingCharacters(in: .whitespaces) }
            if let s = queryParam(q, "state"), !s.isEmpty { state = s.trimmingCharacters(in: .whitespaces) }
        } else {
            code = text
        }
        return (code, state)
    }

    public func loginComplete(email: String, state: String, callback: String) throws -> Store.Account {
        let cb = DiaClient.parseCallback(callback, fallbackState: state)
        if cb.code.isEmpty { throw DiaException("回调里没有 code") }
        let dev = Device.generate()
        let blob = dev.signedBlob()
        let body: [String: Any] = [
            "code": cb.code, "state": cb.state, "email": email.trimmingCharacters(in: .whitespacesAndNewlines),
            "deviceId": dev.uuid, "deviceSignature": blob
        ]
        let r = try accountCall("POST", "/signin/initialAuth?embed_flow=true", token: nil, dev: dev, body: body)
        if r.status != 200 { throw DiaException("initialAuth HTTP \(r.status): \(r.text().prefix(200))", status: r.status) }
        let j = r.json()
        let res = (j["result"] as? [String: Any]) ?? j
        guard let tok = res["token"] as? String, !tok.isEmpty else { throw DiaException("没有拿到 token: \(r.text().prefix(200))") }
        let acc = Store.Account()
        acc.uuid = dev.uuid; acc.skHex = dev.skHex; acc.pkHex = dev.pkHex
        acc.token = tok
        acc.refreshToken = res["refreshToken"] as? String ?? ""
        acc.userID = res["userID"] as? String ?? ""
        let em = email.trimmingCharacters(in: .whitespacesAndNewlines)
        acc.email = em.isEmpty ? Store.emailFromToken(tok) : em
        acc.telemetryId = Store.randomHex(32)
        acc.addedAt = String(Int64(Date().timeIntervalSince1970 * 1000))
        return acc
    }

    // ---------------- usage ----------------
    public struct Usage {
        public var ok = false
        public var error = ""
        public var tier = ""
        public var usedPercent = -1
        public var limitPercent = 100
        public var periodEndsAt: Int64 = 0
        public var overallEndsAt: Int64 = 0
    }

    public func fetchUsage(_ acc: Store.Account) throws -> Usage {
        var u = Usage()
        let tok = try ensureToken(acc)
        let dev = acc.device()
        try ensureCf(DiaClient.accountHost, auth: "Bearer " + tok, deviceHeader: dev.signedHeader())
        var h = baseHeaders(token: tok, dev: dev)
        h["Content-Type"] = "application/json"
        if let ck = cookieHeader(DiaClient.accountHost) { h["Cookie"] = ck }
        let r = try RawHttp.request(proxyUrl: proxy, host: DiaClient.accountHost, method: "POST", path: "/subscription/v2/usage", headers: h, body: Data("{}".utf8), timeoutMs: 60000)
        storeCookies(DiaClient.accountHost, r)
        if r.status != 200 { throw DiaException("usage HTTP \(r.status): \(r.text().prefix(200))", status: r.status) }
        let j = r.json()
        let res = (j["result"] as? [String: Any]) ?? j
        guard let trial = res["trialLimit"] as? [String: Any] else { u.ok = true; return u }
        u.tier = trial["tier"] as? String ?? ""
        if let overall = trial["overall"] as? [String: Any] {
            u.overallEndsAt = (overall["endsAt"] as? NSNumber)?.int64Value ?? 0
        }
        if let sess = trial["currentSession"] as? [String: Any] {
            if let period = sess["period"] as? [String: Any] {
                u.periodEndsAt = (period["endsAt"] as? NSNumber)?.int64Value ?? 0
            }
            if let lim = sess["usageLimitUnits"] as? [String: Any], let n = lim["minorUnits"] as? NSNumber { u.limitPercent = n.intValue }
            if let used = sess["usedUnits"] as? [String: Any], let n = used["minorUnits"] as? NSNumber { u.usedPercent = n.intValue }
        }
        u.ok = true
        return u
    }
}
