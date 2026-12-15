import Security
import Foundation
import CryptoKit

/// Dia 的 Watchtower 端到端加密：ChaCha20-Poly1305 + 定长 AAD 拼接。
/// AAD 字节布局与 dia-gateway 的 linux server.mjs 及安卓 Watchtower.java 逐字节一致。
public enum Watchtower {
    public static let label = Data("ai-watchtower/e2e/v1".utf8)
    public static let nonceLen = 12
    public static let contextLen = 16
    public static let tagLen = 16

    private static func u64(_ n: UInt64) -> Data {
        var v = n.bigEndian
        return Data(bytes: &v, count: 8)
    }

    private static func lp(_ d: Data) -> Data {
        var out = u64(UInt64(d.count))
        out.append(d)
        return out
    }

    /// 请求 AAD：label ‖ 00 00 ‖ context ‖ "POST" ‖ path ‖ 16×00 ‖ "body"
    public static func reqAad(ctx: Data, path: String) -> Data {
        var o = Data()
        o.append(label)
        o.append(contentsOf: [0x00, 0x00])
        o.append(ctx)
        o.append(lp(Data("POST".utf8)))
        o.append(lp(Data(path.utf8)))
        o.append(Data(count: 16))
        o.append(lp(Data("body".utf8)))
        return o
    }

    /// 响应 AAD：label ‖ 00 01 ‖ context ‖ "POST" ‖ path ‖ seq ‖ status ‖ event
    /// - Parameter sse: true 时事件名统一成 "sse:<event>"；错误体是 false（事件名就是 "body"）
    public static func respAad(ctx: Data, path: String, seq: UInt64, status: String, event: String, sse: Bool = true) -> Data {
        var ev = event
        if sse && !ev.hasPrefix("sse:") { ev = "sse:" + ev }
        var o = Data()
        o.append(label)
        o.append(contentsOf: [0x00, 0x01])
        o.append(ctx)
        o.append(lp(Data("POST".utf8)))
        o.append(lp(Data(path.utf8)))
        o.append(u64(seq))
        o.append(lp(Data(status.utf8)))
        o.append(lp(Data(ev.utf8)))
        return o
    }

    public static func seal(key: Data, nonce: Data, plaintext: Data, aad: Data) throws -> Data {
        let n = try ChaChaPoly.Nonce(data: nonce)
        let box = try ChaChaPoly.seal(plaintext, using: SymmetricKey(data: key), nonce: n, authenticating: aad)
        return box.ciphertext + box.tag
    }

    public static func open(key: Data, nonce: Data, sealed: Data, aad: Data) throws -> Data {
        guard sealed.count >= tagLen else { throw WatchtowerError.badInput }
        let ct = sealed.prefix(sealed.count - tagLen)
        let tag = sealed.suffix(tagLen)
        let n = try ChaChaPoly.Nonce(data: nonce)
        let box = try ChaChaPoly.SealedBox(nonce: n, ciphertext: ct, tag: tag)
        return try ChaChaPoly.open(box, using: SymmetricKey(data: key), authenticating: aad)
    }

    public static func sealBody(plaintext: Data, key: Data, ctx: Data, path: String) throws -> Data {
        var nonce = Data(count: nonceLen)
        nonce.withUnsafeMutableBytes { _ = SecRandomCopyBytes(kSecRandomDefault, nonceLen, $0.baseAddress!) }
        let blk = try seal(key: key, nonce: nonce, plaintext: plaintext, aad: reqAad(ctx: ctx, path: path))
        return nonce + blk
    }

    public static func randomCtx() -> Data {
        var b = Data(count: contextLen)
        b.withUnsafeMutableBytes { _ = SecRandomCopyBytes(kSecRandomDefault, contextLen, $0.baseAddress!) }
        return b
    }

    public static func contextHeader(_ ctx: Data) -> String {
        "v1:" + base64URLNoPad(ctx)
    }

    public static func base64URLNoPad(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}

public enum WatchtowerError: Error { case badInput }
