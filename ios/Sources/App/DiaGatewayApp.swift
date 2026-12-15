import SwiftUI

@main
struct DiaGatewayApp: App {
    @StateObject private var state = AppState.shared
    var body: some Scene {
        WindowGroup {
            ContentView().environmentObject(state)
        }
    }
}
