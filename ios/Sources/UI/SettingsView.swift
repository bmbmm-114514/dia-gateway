import SwiftUI

struct SettingsView: View {
    @EnvironmentObject var state: AppState
    @Environment(\.dismiss) private var dismiss
    @State private var proxy = ""
    @State private var port = ""
    @State private var apiKey = ""
    @State private var errProxy = ""
    @State private var errPort = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("上游代理") {
                    TextField("如 http://100.64.0.2:17890（留空直连）", text: $proxy)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    if !errProxy.isEmpty { Text(errProxy).font(.caption).foregroundColor(.red) }
                    Text("只填端口（如 7890）会当成 http://127.0.0.1:7890").font(.caption2).foregroundColor(.secondary)
                }
                Section("本地端口") {
                    TextField("18902", text: $port).keyboardType(.numberPad)
                    if !errPort.isEmpty { Text(errPort).font(.caption).foregroundColor(.red) }
                }
                Section("API Key") {
                    TextField("留空不校验", text: $apiKey)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                }
                Section {
                    Button("保存") { save() }
                }
            }
            .navigationTitle("设置")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } } }
            .onAppear { proxy = Prefs.proxy(); port = String(Prefs.port()); apiKey = Prefs.apiKey() }
        }
    }

    private func save() {
        errProxy = ""; errPort = ""
        let p = RawHttp.normalizeProxy(proxy)
        do { _ = try RawHttp.parseProxy(p) } catch { errProxy = error.localizedDescription; return }
        guard let pt = Int(port.trimmingCharacters(in: .whitespaces)), pt >= 1 && pt <= 65535 else {
            errPort = "端口范围必须在 1 - 65535 之间"; return
        }
        Prefs.setProxy(p); Prefs.setPort(pt); Prefs.setApiKey(apiKey)
        if state.running { state.restart() }
        dismiss()
    }
}
