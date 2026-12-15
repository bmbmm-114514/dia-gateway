import Foundation

public enum Prefs {
    private static let proxyKey = "proxy"
    private static let portKey = "port"
    private static let apiKeyKey = "api_key"

    private static var d: UserDefaults { .standard }

    public static func port() -> Int {
        let v = d.integer(forKey: portKey)
        return v > 0 ? v : Gateway.defaultPort
    }
    public static func setPort(_ p: Int) { d.set(p, forKey: portKey) }

    public static func proxy() -> String {
        RawHttp.normalizeProxy(d.string(forKey: proxyKey) ?? Gateway.defaultProxy)
    }
    public static func setProxy(_ p: String) { d.set(RawHttp.normalizeProxy(p), forKey: proxyKey) }

    public static func apiKey() -> String { d.string(forKey: apiKeyKey) ?? "" }
    public static func setApiKey(_ k: String) { d.set(k.trimmingCharacters(in: .whitespacesAndNewlines), forKey: apiKeyKey) }
}
