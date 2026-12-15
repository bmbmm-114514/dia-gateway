import XCTest
@testable import DiaGateway
import CryptoKit

final class ProtocolTests: XCTestCase {
    // 测试向量由 Node 的同一套 Watchtower 实现（linux server.mjs）生成
    let key = Hex.decode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
    let nonce = Hex.decode("a0a1a2a3a4a5a6a7a8a9aaab")
    let ctx = Hex.decode("101112131415161718191a1b1c1d1e1f")

    func testReqAadMatchesNode() {
        XCTAssertEqual(Hex.encode(Watchtower.reqAad(ctx: ctx, path: "/claude/messages")), "61692d7761746368746f7765722f6532652f76310000101112131415161718191a1b1c1d1e1f0000000000000004504f535400000000000000102f636c617564652f6d65737361676573000000000000000000000000000000000000000000000004626f6479")
    }

    func testRespAadMatchesNode() {
        XCTAssertEqual(Hex.encode(Watchtower.respAad(ctx: ctx, path: "/claude/messages", seq: 3, status: "200", event: "content_block_delta")), "61692d7761746368746f7765722f6532652f76310001101112131415161718191a1b1c1d1e1f0000000000000004504f535400000000000000102f636c617564652f6d657373616765730000000000000003000000000000000332303000000000000000177373653a636f6e74656e745f626c6f636b5f64656c7461")
    }

    func testErrorAadMatchesNode() {
        XCTAssertEqual(Hex.encode(Watchtower.respAad(ctx: ctx, path: "/claude/messages", seq: 0, status: "400", event: "body", sse: false)), "61692d7761746368746f7765722f6532652f76310001101112131415161718191a1b1c1d1e1f0000000000000004504f535400000000000000102f636c617564652f6d65737361676573000000000000000000000000000000033430300000000000000004626f6479")
    }

    func testSealRequestMatchesNode() throws {
        let plain = Hex.decode("7b226d6f64656c223a22636c617564652d6861696b752d352d35222c226d65737361676573223a5b7b22726f6c65223a2275736572222c22636f6e74656e74223a22e4bda0e5a5bd227d5d7d")
        let sealed = try Watchtower.seal(key: key, nonce: nonce, plaintext: plain, aad: Watchtower.reqAad(ctx: ctx, path: "/claude/messages"))
        XCTAssertEqual(Hex.encode(sealed), "778915302983ae8f9a2d90789d8f999eb036b2d6281f4d9699edf99d530fa67f1fe171efddebc5d1bdee87d271345a7c68b1395d7b2e47a3443b65342944d1ea8bd983f3980c374d008d8ff4e085f661c88d9e58490e4c3dabb6beab")
    }

    func testOpenResponseMatchesNode() throws {
        let sealed = Hex.decode("77890c263d83e097826c9c7a889f938fc23cbfd020013fc7d1b4afd0534ee16809ec62eb8cf384a8b2b585d83f6b5a322fbc3e676d6907f546762762384fddbc93c145ab9d54b08d5f627ea72dc2b42ca752c69a946207347c")
        let aad = Watchtower.respAad(ctx: ctx, path: "/claude/messages", seq: 3, status: "200", event: "content_block_delta")
        let pt = try Watchtower.open(key: key, nonce: nonce, sealed: sealed, aad: aad)
        XCTAssertEqual(Hex.encode(pt), "7b2274797065223a22636f6e74656e745f626c6f636b5f64656c7461222c2264656c7461223a7b2274797065223a22746578745f64656c7461222c2274657874223a22e5a5bd227d7d")
    }

    func testOpenErrorBodyMatchesNode() throws {
        let sealed = Hex.decode("77891d2d3f89b08f9a74d17999898e9afa3bf185613805d2c1bda8c55101ac6218e17fe4dde99ee4e6b99bcf7832172124ad305d6d2c1fee4838296c6e5edcb8d4d95d6c5187e4914e99b6d67fd5d80b65ea7bbc79cee4cf090a37acacb8d9cbf9655d82ea291f9add621d4f0bbb998fdad3ff005438f45ef5eef0")
        let aad = Watchtower.respAad(ctx: ctx, path: "/claude/messages", seq: 0, status: "400", event: "body", sse: false)
        let pt = try Watchtower.open(key: key, nonce: nonce, sealed: sealed, aad: aad)
        XCTAssertEqual(Hex.encode(pt), "7b226572726f72223a7b226d657373616765223a225265717565737420636f6e7461696e7320616e20756e7265636f676e697a656420746f6f6c222c2274797065223a22696e76616c69645f726571756573745f6572726f72227d2c2274797065223a226572726f72227d")
    }

    func testEd25519DeviceSignature() throws {
        let seed = Hex.decode("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        let priv = try Curve25519.Signing.PrivateKey(rawRepresentation: seed)
        XCTAssertEqual(Hex.encode(priv.publicKey.rawRepresentation), "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        let msg = Hex.decode("544553542d555549447c31373030303030303030303030")
        let sig = try priv.signature(for: msg)
        // iOS 17+ 的 CryptoKit 使用随机化 Ed25519 签名（非 RFC 8032 确定性向量），只能验签不能比对固定 hex。
        XCTAssertTrue(priv.publicKey.isValidSignature(sig, for: msg))
        XCTAssertEqual(sig.count, 64)
    }

    func testDeviceSignedBlobFormat() {
        let dev = Device(uuid: "TEST-UUID", skHex: "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60", pkHex: "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        let blob = dev.signedBlob()
        let raw = Data(base64Encoded: blob)!
        let s = String(data: raw, encoding: .utf8)!
        let parts = s.components(separatedBy: "|")
        XCTAssertEqual(parts.count, 3)
        XCTAssertEqual(parts[2], "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        let header = dev.signedHeader()
        XCTAssertTrue(header.hasPrefix("TEST-UUID:"))
    }

    func testProxyNormalize() throws {
        XCTAssertEqual(RawHttp.normalizeProxy("7890"), "http://127.0.0.1:7890")
        XCTAssertEqual(RawHttp.normalizeProxy("127.0.0.1:7890"), "http://127.0.0.1:7890")
        XCTAssertEqual(RawHttp.normalizeProxy("http://100.64.0.2:17890"), "http://100.64.0.2:17890")
        XCTAssertEqual(RawHttp.normalizeProxy(""), "")
        XCTAssertNil(try RawHttp.parseProxy(""))
        let p = try RawHttp.parseProxy("7890")!
        XCTAssertEqual(p.0, "127.0.0.1"); XCTAssertEqual(p.1, 7890)
        XCTAssertThrowsError(try RawHttp.parseProxy("://bad"))
    }

    func testParseCallback() {
        let a = DiaClient.parseCallback("https://auth.diabrowser.com/sso?state=abc&code=XYZ", fallbackState: "")
        XCTAssertEqual(a.code, "XYZ"); XCTAssertEqual(a.state, "abc")
        let b = DiaClient.parseCallback("?code=123&state=s2", fallbackState: "")
        XCTAssertEqual(b.code, "123"); XCTAssertEqual(b.state, "s2")
        let c = DiaClient.parseCallback("justacode", fallbackState: "fs")
        XCTAssertEqual(c.code, "justacode"); XCTAssertEqual(c.state, "fs")
    }

    func testStateFromRedirect() {
        let u = "https://id.atlassian.com/login?application=dia--windowsv2&continue=https%3A%2F%2Fauth.atlassian.com%2Fauthorize%3Fstate%3Dst123%26foo%3D1"
        XCTAssertEqual(DiaClient.stateFromRedirect(u), "st123")
    }
}
