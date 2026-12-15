# Dia 网关

把 Dia 浏览器（diabrowser.com）内置的 Claude 模型接成**本地 OpenAI / Anthropic 兼容接口**，任何客户端（SillyTavern / ChatBox / Claude Code / Cherry Studio…）都能像选普通模型一样选 `claude-opus-5-5`。

非官方，走客户端私有协议（Watchtower E2E 加密），仅使用自己的 Dia 账号。

## 两部分

> 遇到报错先查 [常见错误速查（FAQ）](docs/FAQ.md)。

| 目录 | 说明 |
|---|---|
| [`linux/`](linux/) | 服务端：Node 单文件服务 + Docker，一键部署脚本 `deploy.sh`，带 Web 管理页（多账号管理） |
| [`android/`](android/) | 安卓 App：Gradle 工程，Material 3 界面，本机前台服务提供 `127.0.0.1:18902/v1`，多账号 + 额度显示 |

```
客户端  ──►  dia-proxy (Linux/Docker, 19198)  ──►  Dia 上游
  或    ──►  Dia 网关 App (Android, 18902)    ──►  Dia 上游
```

## Linux 一键部署

```bash
cd linux
bash deploy.sh              # 有 Docker 用 Docker compose，没有则用本机 Node（root 时注册 systemd 服务）
```

脚本会：
1. 首次运行生成 `.env`（随机管理密码）
2. 用 Docker（或本机 node ≥ 18 + systemd / nohup）启动 `server.mjs`
3. 打印管理页地址：`http://127.0.0.1:19198/admin`

常用参数：`bash deploy.sh --port 19198`，`bash deploy.sh --no-docker`。

### 网络要求

Dia 的 `account.diabrowser.engineering` / `ai-service.diabrowser.engineering` 经 Cloudflare，部分出口会被 403/470。
在 `.env` 里设 `DIA_PROXY=http://127.0.0.1:7890`（任选一个 HTTP 代理，出口需能访问 Dia）即可；
留空表示直连。实测新加坡家宽、部分日本节点可用，香港多数不可用。

### 管理账号

打开 `/admin`，浏览器会弹登录框（用户 `DIA_ADMIN_USER` / 密码 `DIA_ADMIN_PASS`），或者：
- **方式一**：填邮箱 → 生成 Atlassian 登录链接 → 登录后把地址栏里 `auth.diabrowser.com/sso?...&code=...` 整条地址粘回来 → 完成登录
- **方式二**：直接粘贴 `state.json` / `accounts.json` 的 JSON

API 调用：`Authorization: Bearer <DIA_ADMIN_PASS>` 或 `x-api-key: <DIA_ADMIN_PASS>` 或 Basic 认证。

### 接口

- `POST /v1/chat/completions`（OpenAI，支持 stream）
- `POST /v1/messages`（Anthropic，支持 stream）
- `GET /v1/models`
- `GET /health`（免鉴权）
- `GET /admin` Web 管理页

## Android App

```bash
cd android
gradle :app:assembleRelease         # 产物 app/build/outputs/apk/release/app-release.apk
# arm64 机器若 aapt2 架构不匹配：
gradle :app:assembleRelease -Pandroid.aapt2FromMavenOverride=$(command -v aapt2)
```

装好后：设置里填上游代理（如果需要）→ 添加 Dia 账号（Atlassian 登录）→ 启动网关 → 客户端填 `http://127.0.0.1:18902/v1`。
支持多账号切换、token 续期、额度显示（已用百分比）。

## 注意

- 仅在**自己的账号**上使用；上游有反滥用风控（470 counterabuse / 403），别高频探测或共享账号
- 这是非官方接口，随时可能变化
- 管理页/API 不要无密码暴露公网；部署脚本默认只监听 `127.0.0.1`，前面建议放 nginx/caddy 做 TLS
