import UIKit
import SwiftUI

struct ContentView: View {
    @EnvironmentObject var state: AppState
    @State private var showSettings = false
    @State private var showAddAccount = false
    @State private var tick = 0
    @State private var logsText = ""
    @State private var errorsText = ""
    @State private var showLogs = false

    let timer = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 14) {
                    gatewayCard
                    accountsCard
                    usageCard
                    guideCard
                    errorLogsCard
                    logsCard
                }
                .padding(16)
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle("Dia 网关")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { showSettings = true } label: { Label("设置", systemImage: "gearshape") }
                }
            }
        }
        .sheet(isPresented: $showSettings) { SettingsView().environmentObject(state) }
        .sheet(isPresented: $showAddAccount) { AddAccountView().environmentObject(state) }
        .onReceive(timer) { _ in
            tick += 1
            logsText = Lg.tail()
            errorsText = Lg.errors()
            state.poll = state.storeRef.isPoll()
            state.accountCount = state.storeRef.list().count
            state.currentEmail = state.storeRef.current()?.email ?? ""
        }
        .onAppear {
            logsText = Lg.tail(); errorsText = Lg.errors()
        }
    }

    private var baseUrl: String { "http://127.0.0.1:\(state.gatewayPort())/v1" }

    private var gatewayCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("网关服务").font(.headline)
                Spacer()
                Text(state.running ? "运行中" : "已停止")
                    .font(.caption).bold()
                    .padding(.horizontal, 8).padding(.vertical, 3)
                    .background(state.running ? Color.green.opacity(0.18) : Color.gray.opacity(0.18))
                    .foregroundColor(state.running ? .green : .secondary)
                    .clipShape(Capsule())
            }
            HStack {
                Text(baseUrl).font(.system(.footnote, design: .monospaced)).textSelection(.enabled)
                Spacer()
                Button("复制") { UIPasteboard.general.string = baseUrl }
            }
            if !state.lastError.isEmpty && !state.running {
                Text(state.lastError).font(.caption).foregroundColor(.red)
            }
            HStack {
                Button(state.running ? "停止网关" : "启动网关") {
                    if state.running { state.stop() } else { state.start() }
                }
                .buttonStyle(.borderedProminent)
                .tint(state.running ? .red : .accentColor)
                if state.running {
                    Button("重启") { state.restart() }.buttonStyle(.bordered)
                }
            }
            Text("监听 0.0.0.0:\(state.gatewayPort()) · 代理 \(Prefs.proxy().isEmpty ? "直连" : Prefs.proxy())")
                .font(.caption2).foregroundColor(.secondary)
        }
        .padding(16)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private var accountsCard: some View {
        let accounts = state.storeRef.list()
        let curIdx = state.storeRef.currentIndex()
        return VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("Dia 账号").font(.headline)
                Spacer()
                Text("\(accounts.count) 个账号").font(.caption).foregroundColor(.secondary)
            }
            if accounts.isEmpty {
                Text("暂无账号，点击「添加账号」通过系统浏览器完成 Atlassian 登录")
                    .font(.footnote).foregroundColor(.secondary)
            } else {
                ForEach(Array(accounts.enumerated()), id: \.offset) { idx, acc in
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(acc.email.isEmpty ? acc.uuid.prefix(8).description : acc.email).font(.subheadline).bold()
                            if idx == curIdx {
                                Text("当前").font(.caption2).padding(.horizontal, 6).padding(.vertical, 2)
                                    .background(Color.blue.opacity(0.15)).foregroundColor(.blue).clipShape(Capsule())
                            }
                            Spacer()
                            if idx != curIdx {
                                Button("设为当前") { state.storeRef.setCurrent(idx); state.refreshFromStore() }.font(.caption).buttonStyle(.bordered)
                            }
                            Button(role: .destructive) { state.storeRef.remove(idx); state.refreshFromStore() } label: {
                                Image(systemName: "trash")
                            }.font(.caption).buttonStyle(.bordered)
                        }
                        Text("UUID \(acc.uuid.prefix(8)) · Token \(tokenDesc(acc))").font(.caption2).foregroundColor(.secondary).monospaced()
                    }
                    .padding(10)
                    .background(Color(.tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
                }
            }
            HStack {
                Button { showAddAccount = true } label: { Label("添加账号", systemImage: "person.badge.plus") }.buttonStyle(.borderedProminent)
                Button { refreshCurrentToken() } label: { Label("刷新当前 Token", systemImage: "arrow.clockwise") }.buttonStyle(.bordered)
            }
            Toggle("账号轮询", isOn: Binding(get: { state.storeRef.isPoll() }, set: { v in
                state.storeRef.setPoll(v); state.poll = v
                Lg.i(v ? "已开启账号轮询：请求将轮流使用所有账号" : "已关闭账号轮询：只使用当前账号")
            })).font(.subheadline)
            Text(state.storeRef.isPoll() ? "每次请求按顺序轮流使用所有账号" : "所有请求只使用「当前」账号").font(.caption2).foregroundColor(.secondary)
            Button { exportAccounts() } label: { Label("导出账号 JSON", systemImage: "square.and.arrow.up") }.buttonStyle(.bordered)
        }
        .padding(16)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private func tokenDesc(_ acc: Store.Account) -> String {
        let exp = Store.expFromToken(acc.token)
        if acc.token.isEmpty { return acc.hasRefresh ? "无（可续期）" : "无" }
        if exp <= 0 { return "状态未知" }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        if now >= exp { return acc.hasRefresh ? "已过期（可续期）" : "已过期" }
        let f = DateFormatter(); f.dateFormat = "HH:mm"
        return "有效至 \(f.string(from: Date(timeIntervalSince1970: Double(exp)/1000)))"
    }

    private func refreshCurrentToken() {
        guard let acc = state.storeRef.current() else { return }
        let proxy = Prefs.proxy()
        let store = state.storeRef
        DispatchQueue.global().async {
            do {
                let c = DiaClient(store: store, proxy: proxy)
                try c.refresh(acc)
                DispatchQueue.main.async { state.refreshFromStore(); Lg.i("Token 已刷新：\(acc.email)") }
            } catch {
                Lg.w("刷新 Token 失败: \(error.localizedDescription)")
            }
        }
    }

    private func exportAccounts() {
        let text = state.storeRef.exportJsonString()
        UIPasteboard.general.string = text
        Lg.i("已导出账号 JSON 到剪贴板（\(state.storeRef.list().count) 个账号）")
    }

    private var usageCard: some View {
        UsageCard().environmentObject(state)
    }

    private var guideCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("使用说明").font(.headline)
            Text("Base URL：\(baseUrl)").font(.system(.caption, design: .monospaced))
            Text("本地 API Key：\(Prefs.apiKey().isEmpty ? "未设置（不校验）" : Prefs.apiKey())").font(.caption)
            Text("可用模型：").font(.caption).foregroundColor(.secondary)
            ForEach(DiaClient.modelIds, id: \.self) { m in
                Button(m) { UIPasteboard.general.string = m }.font(.system(.caption, design: .monospaced)).buttonStyle(.bordered)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private var errorLogsCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("错误日志").font(.headline).foregroundColor(.red)
                Spacer()
                Button("复制") { UIPasteboard.general.string = errorsText }
                Button("清空") { Lg.clearErrors(); errorsText = Lg.errors() }
            }
            ScrollView {
                Text(errorsText.isEmpty ? "暂无错误日志" : errorsText)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundColor(errorsText.isEmpty ? .secondary : .red)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .textSelection(.enabled)
            }
            .frame(height: 140)
            .padding(10)
            .background(Color(.tertiarySystemBackground), in: RoundedRectangle(cornerRadius: 10))
        }
        .padding(16)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private var logsCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("运行日志").font(.headline)
                Spacer()
                Button("复制") { UIPasteboard.general.string = logsText }
                Button("清空") { Lg.clear(); logsText = Lg.tail(); errorsText = Lg.errors() }
            }
            ScrollView {
                Text(logsText.isEmpty ? "暂无日志输出" : logsText)
                    .font(.system(size: 11, design: .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .textSelection(.enabled)
            }
            .frame(height: 180)
            .padding(10)
            .background(Color(.tertiarySystemBackground), in: RoundedRectangle(cornerRadius: 10))
        }
        .padding(16)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }
}

struct UsageCard: View {
    @EnvironmentObject var state: AppState
    @State private var usage: DiaClient.Usage?
    @State private var loading = false
    @State private var errorText = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("试用额度").font(.headline)
                Spacer()
                Button { load() } label: { Label("刷新", systemImage: "arrow.clockwise") }.font(.caption)
            }
            if loading { ProgressView().frame(maxWidth: .infinity).padding(.vertical, 8) }
            else if !errorText.isEmpty { Text("获取额度失败：\(errorText)").font(.caption).foregroundColor(.red) }
            else if let u = usage {
                Text(u.tier.isEmpty ? "无试用限制 / 未知计划" : u.tier).font(.subheadline).bold()
                if u.usedPercent >= 0 {
                    ProgressView(value: Double(min(u.usedPercent, u.limitPercent)), total: Double(max(1, u.limitPercent)))
                    Text("已用 \(u.usedPercent)% / \(u.limitPercent)%").font(.caption)
                }
                Text("下次重置：\(fmt(u.periodEndsAt))").font(.caption2).foregroundColor(.secondary)
                Text("试用总到期：\(fmt(u.overallEndsAt))").font(.caption2).foregroundColor(.secondary)
            } else {
                Text("点击「刷新」查询当前账号额度").font(.caption).foregroundColor(.secondary)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
        .onAppear { if state.storeRef.current() != nil && usage == nil { load() } }
    }

    private func fmt(_ epoch: Int64) -> String {
        guard epoch > 0 else { return "—" }
        let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd HH:mm"
        return f.string(from: Date(timeIntervalSince1970: TimeInterval(epoch)))
    }

    private func load() {
        guard let acc = state.storeRef.current() else { errorText = "还没有账号"; return }
        loading = true; errorText = ""
        let proxy = Prefs.proxy(); let store = state.storeRef
        DispatchQueue.global().async {
            do {
                let c = DiaClient(store: store, proxy: proxy)
                let u = try c.fetchUsage(acc)
                DispatchQueue.main.async { usage = u; loading = false }
            } catch {
                DispatchQueue.main.async { errorText = error.localizedDescription; loading = false }
            }
        }
    }
}
