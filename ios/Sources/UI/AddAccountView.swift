import SwiftUI
import UIKit

struct AddAccountView: View {
    @EnvironmentObject var state: AppState
    @Environment(\.dismiss) private var dismiss

    @State private var email = ""
    @State private var busy = false
    @State private var status = ""
    @State private var statusError = false
    @State private var redirectUrl: String = ""
    @State private var loginState: String = ""
    @State private var callback: String = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("Dia 账号邮箱") {
                    TextField("you@example.com", text: $email)
                        .keyboardType(.emailAddress).textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("获取登录链接") { begin() }.disabled(busy || email.isEmpty)
                }
                if !redirectUrl.isEmpty {
                    Section("登录步骤") {
                        Text("1. 点下方按钮在 Safari 中打开 Atlassian 登录页\n2. 登录后浏览器会停在 auth.diabrowser.com/sso?state=…&code=…（页面空白，正常）\n3. 复制地址栏整条链接，粘贴到下面，点「完成登录」")
                            .font(.footnote)
                        Button("在 Safari 中打开登录页") {
                            if let u = URL(string: redirectUrl) { UIApplication.shared.open(u) }
                        }
                        Text(redirectUrl).font(.system(size: 10, design: .monospaced)).foregroundColor(.secondary).textSelection(.enabled)
                    }
                    Section("回调地址") {
                        TextEditor(text: $callback).frame(minHeight: 70).font(.system(size: 12, design: .monospaced))
                        Button("从剪贴板粘贴") {
                            if let s = UIPasteboard.general.string, !s.isEmpty { callback = s.trimmingCharacters(in: .whitespacesAndNewlines) }
                        }
                        Button("完成登录") { complete() }.disabled(busy || callback.isEmpty)
                    }
                }
                if !status.isEmpty {
                    Section { Text(status).font(.footnote).foregroundColor(statusError ? .red : .secondary) }
                }
                if busy { ProgressView() }
            }
            .navigationTitle("添加 Dia 账号")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
        }
    }

    private func begin() {
        busy = true; status = "正在请求登录链接…"; statusError = false
        let em = email.trimmingCharacters(in: .whitespacesAndNewlines)
        let proxy = Prefs.proxy()
        DispatchQueue.global().async {
            do {
                let c = DiaClient(store: state.storeRef, proxy: proxy)
                let lb = try c.loginBegin(em)
                DispatchQueue.main.async {
                    busy = false
                    redirectUrl = lb.redirectUrl
                    loginState = lb.state
                    status = "请在 Safari 中登录 Atlassian，然后粘贴回调地址"
                }
            } catch {
                DispatchQueue.main.async { busy = false; status = "失败：\(error.localizedDescription)"; statusError = true }
            }
        }
    }

    private func complete() {
        busy = true; status = "正在换取凭据…"; statusError = false
        let raw = callback.trimmingCharacters(in: .whitespacesAndNewlines)
        let em = email.trimmingCharacters(in: .whitespacesAndNewlines)
        let st = loginState
        let proxy = Prefs.proxy()
        let store = state.storeRef
        DispatchQueue.global().async {
            do {
                let c = DiaClient(store: store, proxy: proxy)
                let acc = try c.loginComplete(email: em, state: st, callback: raw)
                store.add(acc)
                Lg.i("登录成功：\(acc.email) · 新设备 \(acc.uuid.prefix(8))…")
                DispatchQueue.main.async {
                    busy = false
                    status = "✅ 登录成功：\(acc.email)"
                    state.refreshFromStore()
                    if state.running { state.restart() }
                }
            } catch {
                DispatchQueue.main.async { busy = false; status = "❌ 登录失败：\(error.localizedDescription)"; statusError = true }
            }
        }
    }
}
