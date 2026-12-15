import Foundation
import CryptoKit
import Security

/// Dia 设备身份：Ed25519 种子 + 大写 UUID。
/// 签名块：base64( hex(时间戳毫秒十进制) | hex(签名) | hex(公钥) )，签名内容 "<UUID>|<ts>"。
public struct Device {
    public let uuid: String
    public let skHex: String
    public let pkHex: String

    public init(uuid: String, skHex: String, pkHex: String) {
        self.uuid = uuid
        self.skHex = skHex
        self.pkHex = pkHex
    }

    public static func generate() -> Device {
        var seed = Data(count: 32)
        _ = seed.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 32, $0.baseAddress!) }
        let priv = try! Curve25519.Signing.PrivateKey(rawRepresentation: seed)
        let pub = priv.publicKey.rawRepresentation
        return Device(uuid: UUID().uuidString.uppercased(), skHex: Hex.encode(seed), pkHex: Hex.encode(pub))
    }

    /// 每次请求重新签：时间戳随请求变。
    public func signedBlob() -> String {
        let ts = Int64(Date().timeIntervalSince1970 * 1000)
        let tsStr = String(ts)
        let seed = Hex.decode(skHex)
        let key = try! Curve25519.Signing.PrivateKey(rawRepresentation: seed)
        let sig = try! key.signature(for: Data((uuid + "|" + tsStr).utf8))
        let tsHex = Hex.encode(Data(tsStr.utf8))
        let inner = tsHex + "|" + Hex.encode(sig) + "|" + pkHex
        return Data(inner.utf8).base64EncodedString()
    }

    public func signedHeader() -> String {
        uuid + ":" + signedBlob()
    }
}
