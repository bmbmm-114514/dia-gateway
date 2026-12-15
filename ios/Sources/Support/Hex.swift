import Foundation

public enum Hex {
    public static func encode(_ data: Data) -> String {
        var s = ""
        s.reserveCapacity(data.count * 2)
        for b in data { s += String(format: "%02x", b) }
        return s
    }
    public static func decode(_ hex: String) -> Data {
        var out = Data()
        var i = hex.startIndex
        while i < hex.endIndex {
            let j = hex.index(i, offsetBy: 2, limitedBy: hex.endIndex) ?? hex.endIndex
            let part = hex[i..<j]
            if let v = UInt8(part, radix: 16) { out.append(v) }
            i = j
        }
        return out
    }
}

public enum Base64URL {
    public static func encode(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
    public static func decode(_ s: String) -> Data? {
        var t = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while t.count % 4 != 0 { t += "=" }
        return Data(base64Encoded: t)
    }
}
