import Foundation
import Combine

/// 全局应用状态：网关运行控制。
@MainActor
public final class AppState: ObservableObject {
    public static let shared = AppState()

    @Published public var running = false
    @Published public var lastError = ""
    @Published public var poll = false
    @Published public var accountCount = 0
    @Published public var currentEmail = ""

    private var gateway: Gateway?
    private var store: Store

    public init() {
        store = Store()
        refreshFromStore()
    }

    public var storeRef: Store { store }

    public func refreshFromStore() {
        store = Store()
        poll = store.isPoll()
        accountCount = store.list().count
        currentEmail = store.current()?.email ?? ""
    }

    public func start() {
        if gateway != nil { return }
        let proxy = Prefs.proxy()
        let port = Prefs.port()
        let apiKey = Prefs.apiKey()
        let client = DiaClient(store: store, proxy: proxy)
        let gw = Gateway(client: client, store: store, port: port, apiKey: apiKey)
        do {
            try gw.start()
            gateway = gw
            running = true
            lastError = ""
        } catch {
            lastError = error.localizedDescription
            Lg.w("启动失败: \(error.localizedDescription)")
            running = false
        }
    }

    public func stop() {
        gateway?.stop()
        gateway = nil
        running = false
        Lg.i("网关已停止")
    }

    public func restart() {
        stop()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in self?.start() }
    }

    public func gatewayPort() -> Int { gateway?.port ?? Prefs.port() }
}
