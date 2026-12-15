import Foundation
import NIOCore
import NIOPosix
import NIOSSL
import NIOHTTP1
import NIOFoundationCompat

/// 手写 HTTP/1.1 over TLS 的极简客户端（经 HTTP CONNECT 代理或直连）。
/// 不走 URLSession：与安卓版经验一致，手写请求字节最稳（系统 HTTP 栈经代理可能被 Cloudflare 403/470）。
public enum RawHttp {

    public struct Response {
        public var status: Int = 0
        public var headers: [String: String] = [:]   // 小写 key
        public var setCookie: [String] = []
        public var body: Data = Data()
        public func text() -> String { String(data: body, encoding: .utf8) ?? "" }
        public func json() -> [String: Any] {
            (try? JSONSerialization.jsonObject(with: body)) as? [String: Any] ?? [:]
        }
    }

    public enum HttpError: Error, LocalizedError {
        case badProxy(String)
        case connect(String)
        case timeout
        case closed
        case badStatus(String)

        public var errorDescription: String? {
            switch self {
            case .badProxy(let p): return "代理地址格式不对（应形如 http://127.0.0.1:7890）：\(p)"
            case .connect(let s): return "连接失败：\(s)"
            case .timeout: return "请求超时"
            case .closed: return "连接被关闭"
            case .badStatus(let s): return s
            }
        }
    }

    /// 规整代理地址：空→""；纯数字→http://127.0.0.1:端口；无协议→补 http://。
    public static func normalizeProxy(_ proxy: String?) -> String {
        guard var p = proxy?.trimmingCharacters(in: .whitespacesAndNewlines), !p.isEmpty else { return "" }
        if p.allSatisfy({ $0.isNumber }) { p = "http://127.0.0.1:" + p }
        if !p.contains("://") { p = "http://" + p }
        return p
    }

    public static func parseProxy(_ proxy: String?) throws -> (String, Int)? {
        let p = normalizeProxy(proxy)
        if p.isEmpty { return nil }
        guard let u = URLComponents(string: p), let host = u.host, !host.isEmpty else { throw HttpError.badProxy(p) }
        let scheme = (u.scheme ?? "").lowercased()
        guard scheme == "http" || scheme == "https" else { throw HttpError.badProxy(p) }
        return (host, u.port ?? (scheme == "https" ? 443 : 80))
    }

    private static let group = MultiThreadedEventLoopGroup(numberOfThreads: 2)
    private static let tlsContext: NIOSSLContext = {
        var cfg = TLSConfiguration.makeClientConfiguration()
        cfg.minimumTLSVersion = .tlsv12
        return try! NIOSSLContext(configuration: cfg)
    }()

    public static func request(proxyUrl: String?, host: String, method: String, path: String,
                               headers: [String: String], body: Data?, timeoutMs: Int) throws -> Response {
        let proxy = try parseProxy(proxyUrl)
        let target = proxy ?? (host, 443)
        let useProxy = proxy != nil

        let channel = try ClientBootstrap(group: group)
            .connectTimeout(.milliseconds(Int64(max(1000, min(timeoutMs, 25000)))))
            .channelInitializer { ch -> EventLoopFuture<Void> in
                if useProxy {
                    // 代理：先做 CONNECT，成功后再由 ProxyConnectHandler 挂 TLS 与 HTTP（避免 TLS 在 CONNECT 前启动）
                    return ch.pipeline.addHandler(ProxyConnectHandler(targetHost: host, targetPort: 443, tlsContext: tlsContext))
                }
                do {
                    let ssl = try NIOSSLClientHandler(context: tlsContext, serverHostname: host)
                    return ch.pipeline.addHandler(ssl).flatMap { ch.pipeline.addHTTPClientHandlers() }
                } catch {
                    return ch.eventLoop.makeFailedFuture(error)
                }
            }
            .connect(host: target.0, port: target.1)
            .wait()

        defer { try? channel.close().wait() }

        let promise = channel.eventLoop.makePromise(of: Response.self)
        try channel.pipeline.addHandler(ResponseCollector(promise: promise)).wait()

        var hh = HTTPHeaders()
        hh.add(name: "Host", value: host)
        for (k, v) in headers where k.lowercased() != "host" { hh.add(name: k, value: v) }
        if let b = body, hh["content-length"] == nil { hh.add(name: "Content-Length", value: String(b.count)) }
        if hh["Connection"] == nil { hh.add(name: "Connection", value: "close") }
        let head = HTTPRequestHead(version: .http1_1, method: HTTPMethod(rawValue: method), uri: path, headers: hh)

        channel.write(HTTPClientRequestPart.head(head), promise: nil)
        if let b = body {
            var buf = channel.allocator.buffer(capacity: b.count)
            buf.writeBytes(b)
            channel.write(HTTPClientRequestPart.body(.byteBuffer(buf)), promise: nil)
        }
        try channel.writeAndFlush(HTTPClientRequestPart.end(nil)).wait()

        let resp = try promise.futureResult.wait()
        return resp
    }
}

/// CONNECT 握手：发 CONNECT，读到 "HTTP/1.x 200" 后移除自身，后续字节交给 TLS 层。
private final class ProxyConnectHandler: ChannelInboundHandler, RemovableChannelHandler, @unchecked Sendable {
    typealias InboundIn = ByteBuffer
    typealias InboundOut = ByteBuffer
    let targetHost: String
    let targetPort: Int
    let tlsContext: NIOSSLContext
    private var buffer = Data()

    init(targetHost: String, targetPort: Int, tlsContext: NIOSSLContext) {
        self.targetHost = targetHost
        self.targetPort = targetPort
        self.tlsContext = tlsContext
    }

    func channelActive(context: ChannelHandlerContext) {
        let req = "CONNECT \(targetHost):\(targetPort) HTTP/1.1\r\nHost: \(targetHost):\(targetPort)\r\n\r\n"
        var buf = context.channel.allocator.buffer(capacity: req.utf8.count)
        buf.writeString(req)
        context.writeAndFlush(NIOAny(buf), promise: nil)
    }

    func channelRead(context: ChannelHandlerContext, data: NIOAny) {
        var buf = unwrapInboundIn(data)
        if let d = buf.readData(length: buf.readableBytes) { buffer.append(d) }
        guard let range = buffer.range(of: Data("\r\n\r\n".utf8)) else { return }
        let headData = buffer.subdata(in: buffer.startIndex..<range.lowerBound)
        let rest = buffer.subdata(in: range.upperBound..<buffer.endIndex)
        let head = String(data: headData, encoding: .isoLatin1) ?? ""
        let ok = head.hasPrefix("HTTP/1.") && head.contains(" 200")
        buffer = Data()
        if !ok {
            context.pipeline.removeHandler(self, promise: nil)
            context.fireErrorCaught(RawHttp.HttpError.badStatus("proxy CONNECT failed: \(head.components(separatedBy: "\r\n").first ?? "")"))
            context.close(promise: nil)
            return
        }
        // CONNECT 成功：先移除自己，再挂 TLS + HTTP，最后把多读到的字节喂给 TLS
        let loop = context.eventLoop
        let restData = rest
        let sslFuture: EventLoopFuture<NIOSSLClientHandler>
        do {
            let ssl = try NIOSSLClientHandler(context: self.tlsContext, serverHostname: self.targetHost)
            sslFuture = loop.makeSucceededFuture(ssl)
        } catch {
            sslFuture = loop.makeFailedFuture(error)
        }
        sslFuture.flatMap { ssl -> EventLoopFuture<Void> in
            context.pipeline.removeHandler(self).flatMap { context.pipeline.addHandler(ssl) }
        }.flatMap {
            context.pipeline.addHTTPClientHandlers()
        }.whenComplete { result in
            switch result {
            case .failure(let e):
                context.fireErrorCaught(e)
                context.close(promise: nil)
            case .success:
                if !restData.isEmpty {
                    var rb = context.channel.allocator.buffer(capacity: restData.count)
                    rb.writeBytes(restData)
                    context.fireChannelRead(NIOAny(rb))
                }
            }
        }
    }

    func errorCaught(context: ChannelHandlerContext, error: Error) {
        context.fireErrorCaught(error)
        context.close(promise: nil)
    }
}

private final class ResponseCollector: ChannelInboundHandler, @unchecked Sendable {
    typealias InboundIn = HTTPClientResponsePart
    let promise: EventLoopPromise<RawHttp.Response>
    var resp = RawHttp.Response()
    var chunks: [Data] = []
    var done = false

    init(promise: EventLoopPromise<RawHttp.Response>) { self.promise = promise }

    func handlerAdded(context: ChannelHandlerContext) {
        context.channel.setOption(ChannelOptions.autoRead, value: true).whenFailure { _ in }
    }

    func channelRead(context: ChannelHandlerContext, data: NIOAny) {
        let part = unwrapInboundIn(data)
        switch part {
        case .head(let head):
            resp.status = Int(head.status.code)
            for (name, value) in head.headers {
                let k = name.lowercased()
                if k == "set-cookie" { resp.setCookie.append(value) }
                else { resp.headers[k] = value }
            }
        case .body(let buf):
            var b = buf
            if let d = b.readData(length: b.readableBytes) { chunks.append(d) }
        case .end:
            finish(success: true, error: nil)
            context.close(promise: nil)
        }
    }

    private func finish(success: Bool, error: Error?) {
        if done { return }
        done = true
        if success {
            resp.body = chunks.reduce(into: Data()) { $0.append($1) }
            promise.succeed(resp)
        } else if let e = error {
            promise.fail(e)
        } else {
            promise.fail(RawHttp.HttpError.closed)
        }
    }

    func errorCaught(context: ChannelHandlerContext, error: Error) {
        finish(success: false, error: error)
        context.close(promise: nil)
    }

    func channelInactive(context: ChannelHandlerContext) {
        finish(success: false, error: RawHttp.HttpError.closed)
    }
}
