import Security
import Foundation

/// 账号存储（UserDefaults JSON，与 Linux accounts.json / Android Store 格式一致）。
public final class Store {
    public static let prefKey = "dia-accounts"

    public final class Account {
        public var uuid = ""
        public var skHex = ""
        public var pkHex = ""
        public var token = ""
        public var refreshToken = ""
        public var userID = ""
        public var email = ""
        public var telemetryId = ""
        public var addedAt = ""

        public init() {}

        public func device() -> Device { Device(uuid: uuid, skHex: skHex, pkHex: pkHex) }

        public func toJson() -> [String: Any] {
            [
                "uuid": uuid, "sk_hex": skHex, "pk_hex": pkHex, "token": token,
                "refreshToken": refreshToken, "userID": userID, "email": email,
                "telemetryId": telemetryId, "addedAt": addedAt
            ]
        }

        public static func fromJson(_ o: [String: Any]) -> Account {
            let a = Account()
            a.uuid = (o["uuid"] as? String) ?? (o["deviceId"] as? String) ?? ""
            a.skHex = (o["sk_hex"] as? String) ?? ""
            a.pkHex = (o["pk_hex"] as? String) ?? ""
            a.token = (o["token"] as? String) ?? (o["accessToken"] as? String) ?? ""
            a.refreshToken = (o["refreshToken"] as? String) ?? (o["refresh_token"] as? String) ?? ""
            a.userID = (o["userID"] as? String) ?? (o["userId"] as? String) ?? ""
            a.email = (o["email"] as? String) ?? ""
            a.telemetryId = (o["telemetryId"] as? String) ?? ""
            a.addedAt = (o["addedAt"] as? String) ?? ""
            if a.telemetryId.isEmpty { a.telemetryId = Store.randomHex(32) }
            if a.email.isEmpty { a.email = Store.emailFromToken(a.token) }
            return a
        }

        public var valid: Bool {
            !uuid.isEmpty && !skHex.isEmpty && !pkHex.isEmpty && (!token.isEmpty || !refreshToken.isEmpty)
        }
        public var hasRefresh: Bool { !refreshToken.isEmpty }
    }

    private let defaults: UserDefaults?
    private var accounts: [Account] = []
    private var currentIdx = 0
    private var poll = false

    public init(defaults: UserDefaults? = .standard) {
        self.defaults = defaults
        load()
    }

    private func load() {
        accounts.removeAll()
        guard let raw = defaults?.string(forKey: Store.prefKey), !raw.isEmpty,
              let data = raw.data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return }
        currentIdx = (j["current"] as? Int) ?? 0
        poll = (j["poll"] as? Bool) ?? false
        if let arr = j["accounts"] as? [[String: Any]] {
            for o in arr {
                let a = Account.fromJson(o)
                if a.valid { accounts.append(a) }
            }
        }
        if currentIdx < 0 || currentIdx >= accounts.count { currentIdx = accounts.isEmpty ? 0 : accounts.count - 1 }
    }

    public func save() {
        var j: [String: Any] = ["current": currentIdx, "poll": poll]
        j["accounts"] = accounts.map { $0.toJson() }
        if let d = try? JSONSerialization.data(withJSONObject: j),
           let s = String(data: d, encoding: .utf8) {
            defaults?.set(s, forKey: Store.prefKey)
        }
    }

    public func list() -> [Account] { accounts }
    public func currentIndex() -> Int { currentIdx }
    public func current() -> Account? {
        guard !accounts.isEmpty else { return nil }
        if currentIdx < 0 || currentIdx >= accounts.count { currentIdx = 0 }
        return accounts[currentIdx]
    }
    public func setCurrent(_ i: Int) { if i >= 0 && i < accounts.count { currentIdx = i; save() } }
    public func isPoll() -> Bool { poll }
    public func setPoll(_ v: Bool) { poll = v; save() }
    public func add(_ a: Account) {
        if a.telemetryId.isEmpty { a.telemetryId = Store.randomHex(32) }
        if a.addedAt.isEmpty { a.addedAt = String(Int64(Date().timeIntervalSince1970 * 1000)) }
        accounts.append(a)
        currentIdx = accounts.count - 1
        save()
    }
    public func remove(_ i: Int) {
        guard i >= 0 && i < accounts.count else { return }
        accounts.remove(at: i)
        if currentIdx >= accounts.count { currentIdx = max(0, accounts.count - 1) }
        save()
    }
    public func update(_ a: Account) { save() }

    /// 导入：支持 {accounts:[...]} / 数组 / 单个账号
    @discardableResult
    public func importJson(_ obj: Any) -> Int {
        var items: [[String: Any]] = []
        if let arr = obj as? [[String: Any]] { items = arr }
        else if let o = obj as? [String: Any] {
            if let arr = o["accounts"] as? [[String: Any]] { items = arr }
            else { items = [o] }
        }
        var added = 0
        for it in items {
            let a = Account.fromJson(it)
            if !a.valid { continue }
            accounts.append(a)
            added += 1
        }
        if added > 0 { currentIdx = accounts.count - 1; save() }
        return added
    }

    public func exportJsonString() -> String {
        var j: [String: Any] = ["current": currentIdx, "poll": poll]
        j["accounts"] = accounts.map { $0.toJson() }
        let data = (try? JSONSerialization.data(withJSONObject: j, options: [.prettyPrinted, .sortedKeys])) ?? Data()
        return String(data: data, encoding: .utf8) ?? "{}"
    }

    // ---------- JWT ----------
    public static func jwtPayload(_ token: String) -> [String: Any] {
        let parts = token.split(separator: ".")
        guard parts.count >= 2, let d = Base64URL.decode(String(parts[1])),
              let o = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] else { return [:] }
        return o
    }
    public static func emailFromToken(_ token: String) -> String {
        (jwtPayload(token)["email"] as? String) ?? ""
    }
    /// 毫秒；0 = 解析不出
    public static func expFromToken(_ token: String) -> Int64 {
        let exp = (jwtPayload(token)["exp"] as? NSNumber)?.int64Value ?? 0
        return exp * 1000
    }
    public static func randomHex(_ bytes: Int) -> String {
        var b = Data(count: bytes)
        _ = b.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, bytes, $0.baseAddress!) }
        return Hex.encode(b)
    }
    public static func randomUuidUpper() -> String { UUID().uuidString.uppercased() }
}
