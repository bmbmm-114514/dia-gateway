# Dia 网关 · Android

把 Dia 浏览器的 Claude 模型（`claude-opus-5-5` 等）包成本机 OpenAI / Anthropic 兼容接口。
Material 3 界面，多账号，带额度显示。

## 结构

```
app/src/main/java/com/dia/gateway/
  MainActivity.java     Material 3 主界面
  LoginActivity.java    登录（Atlassian SSO，在系统浏览器里打开登录页，粘回回调地址）
  DiaClient.java        Dia 协议：refresh / key-exchange / Watchtower 加密聊天 / 登录 / 额度
  Watchtower.java       ChaCha20-Poly1305 + AAD
  RawHttp.java          经 HTTP 代理(CONNECT) 的手写 HTTP/1.1
  Device.java           Ed25519 设备签名（BouncyCastle，本地 jar app/libs/bcprov-jdk18on-1.77.jar）
  Store.java            多账号（SharedPreferences JSON）
  Gateway.java          本地 OpenAI/Anthropic 兼容网关（默认 18902）
  GatewayService.java   前台服务
  Prefs.java / Lg.java  设置 / 日志
```

## 构建

```bash
export ANDROID_HOME=/path/to/android-sdk   # 需要 Android SDK platform 35
gradle :app:assembleRelease
# 产物 app/build/outputs/apk/release/app-release.apk
```

## 用法

1. 启动 App，如果需要代理，在「设置」里填上游代理地址（默认直连；留空即直连）
2. 「添加账号」输入 Dia 邮箱 → 打开 Atlassian 登录页 → 登录后自动拦回调换 token；也可以「导入账号 JSON」（粘贴或选文件，支持 Linux /admin 导出格式）
3. 「启动网关」→ 本机地址 `http://127.0.0.1:18902/v1`
4. 其他 App 填 Base URL，模型 `claude-opus-5-5` 等；API Key 默认不校验（可在设置里设）
5. 额度卡片显示试用额度已用百分比（POST /subscription/v2/usage 的 trialLimit.currentSession）

## 注意

- 上游 470 counterabuse / 403 风控：别高频探测；RawHttp 手写字节 + 浏览器 UA 是为了避开 Cloudflare
- 账号和密码保存在应用私有 SharedPreferences
