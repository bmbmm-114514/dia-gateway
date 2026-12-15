# 常见错误速查（FAQ）

按报错原文里的关键词搜索即可。表格里「版本」指首次修复/带该功能的版本，**最新版见 [Releases](../../releases)**。

## 报错速查表

| 报错原文（搜关键词） | 出处 | 原因 | 怎么办 |
|---|---|---|---|
| `Cannot read properties of null (reading 'sk_hex')` | Linux 管理页点「生成登录链接」 | 全新部署、还没有任何账号时的 bug | **升级到 v1.4+**；旧版可先手动粘贴一个已有账号 JSON 导入 |
| `dia HTTP 400: <一长串 base64>` | 客户端/日志弹窗 | 旧版 dia-proxy / App，错误体没解密。多半是带非白名单工具（`WebFetch`、`soliumbra_reply` 等）被 Dia 整单 400 | **升级到最新版**（工具过滤 v1.1 Linux / v1.2 Android 起、错误体解密 v1.4 起）。升级后能看到明文原因 |
| `Request contains an unrecognized tool` | 明文 JSON | 同上：客户端带了 Dia 白名单外的工具名 | 升级到含工具过滤的版本（Linux v1.1+ / Android v1.2+），会自动丢弃名单外工具 |
| `dropped unsupported tool: xxx` | Android「错误日志」/ 服务端日志 | **不是错误**：工具白名单过滤的正常日志（`xxx` 被丢弃，请求照常） | 忽略即可 |
| `This model does not support assistant message prefill` | dia HTTP 400 明文 | 对话历史最后一条是 assistant（预填充），`claude-opus-4-6` 等不支持 | **升级到 v1.7+**（自动在末尾补一条 user「继续」） |
| `temperature: range: 0..1` | dia HTTP 400 明文 | 客户端传了 0~2 的 temperature（OpenAI 风格），Anthropic/Vertex 只认 0~1 | **升级到 v1.7+**（自动夹到 0~1） |
| `dia HTTP 470` / `dia HTTP 429` + `suspicious_activity` + `request blocked by counterabuse` | 对话或 refreshToken | Dia 上游反滥用风控（不是限流配额、不是程序 bug）：短时间请求太密、长对话刷太多、出口 IP/节点被标、传输层被判定非官方客户端 | **停 10 分钟~1 小时别重试**（越试静默越久）；换节点/换账号；暂停该渠道；客户端降频 |
| `sso_state_expired`（`SSO sign-in session has expired`） | 登录 `initialAuth` | SSO 登录会话约 15 分钟过期：拿链接后隔太久才粘回调地址 | 重新点「生成登录链接 / 添加账号」，浏览器登录后几分钟内赶紧粘贴回调地址完成登录（v1.8 起有中文提示） |
| `SocketTimeoutException: Read timed out` / `502` + `Read timed out` | Android 错误日志 / 客户端 | 长思考模型（opus）响应超过旧版 120 秒读超时 | **升级到 v1.8+**（超时改 600 秒）；或调小 `max_tokens`、换 `claude-haiku-5-5` 等快模型 |
| `SSLException: Read error ... Software caused connection abort` / `SocketException: Software caused connection abort` | Android 错误日志 / 客户端 | 客户端侧连接被掐：VPN/代理断线或切节点、锁屏/切后台被系统冻结、网络波动 | 检查网络/VPN/Tailscale 稳定性；App 关电池优化、保持前台；重试；小请求先测通路 |
| `SSLCertVerificationException` / `PKIX` / 证书错误 | Android | 代理中间人证书（开了 HTTPS 抓包/自签代理）或系统时间不对 | 关掉代理软件的 HTTPS 解密/换正常节点；校对手机时间 |
| `hostname can't be null`（获取登录链接失败） | Android 设置里代理填错 | 上游代理只填了端口（如 `7890`） | **升级 v1.6+**（自动补成 `http://127.0.0.1:7890`）；或填完整 `http://主机:端口`（如 `http://100.64.0.2:17890`） |
| `proxy CONNECT failed` / 连接超时 `100.64.0.2:17890` | Android / Linux | 代理地址不通：没连 Tailscale、mihomo 没开、端口写错 | 确认手机连着 Tailscale、OECT 的 17890 在监听；Linux 部署可把 `DIA_PROXY` 留空直连或填可用代理 |
| `400 The plain HTTP request was sent to HTTPS port` / 403 `Non-compliance ICP Filing` | 浏览器打开管理页 | 地址栏用了 `http://`，管理页是 HTTPS 端口 | 改成 `https://<域名>:19198/admin`（注意 s） |
| `Attention Required! | Cloudflare` 403 | 浏览器/接口 | 出口 IP 被 Cloudflare 拦（地区或节点） | 换出口节点（新加坡/台湾家宽可通），curl 测试要带浏览器 UA |
| `Invalid token`（New API） | New API 调用 | 使用的 New API token 已删除/禁用，不是渠道问题 | 换有效 token 或去 New API 重新生成 |
| `Model xxx is not configured for any group` | New API | 模型名不对：要用带 `dia-` 前缀的名字（`dia-claude-opus-5-5` 等）/分组不对 | 用 `dia-claude-opus-5-5` 等 7 个模型名，确认 token 所在分组有 `default` / `tavern` / `claude` |
| `initialAuth HTTP 470: suspicious_activity` | 登录页 | 登录那一步被反滥用拦（出口/地区与浏览器不一致、短时多次尝试） | 等 1 小时再试、别连点；浏览器和服务器尽量同地区出口；确认账号正常 |
| `SSLError / Connection reset` / 上游 `502 upstream_error` | 任意 | dia-proxy 把上游一切失败统一包成 502（如 470/429/超时），看 `message` 里的原文 | 按 `message` 里真实错误码对照本表 |

## 升级到最新版（回复用）

> 请更新到 **最新版**：GitHub Releases 下载 `dia-gateway-vX.Y.apk`（安卓）或 `dia-gateway-linux-vX.Y.tar.gz`（Linux，解压后 `cd linux && bash deploy.sh`，或 `git pull` 后 `docker compose build --no-cache && docker compose up -d`）。旧版（≤v1.7）有超时 120 秒、工具白名单、错误体解密、代理格式等已知问题。

## 几个概念别混

- **470 / 429 + `counterabuse`**：Dia 上游的**反滥用风控**，不是 OpenAI 的 rate limit，也不是试用额度用完。静默等待，别连续重试。
- **试用额度**：`POST /subscription/v2/usage` 的 `trialLimit`（管理页/App 的「试用额度」卡片显示百分比），和 429 无关。
- **工具白名单**：Dia 上游只认 23 个工具名（`Bash`、`Read`、`Write`、`Edit`、`Glob`、`Grep`、`Task`、`TodoWrite`、`Skill`、`ToolSearch`、`AskUserQuestion`、`PowerShell`、`DeferredToolPlaceholder` 及 `mcp__dia-tools__*`），其他名字会被代理自动过滤掉（日志 `dropped unsupported tool`）。
- **登录有效期**：Atlassian SSO 链接/回调约 15 分钟内有效，超时报 `sso_state_expired`，重新生成链接即可。
- **读超时**：v1.8 起 10 分钟（600 秒），opus 这类慢模型一次响应可能 3~6 分钟，别中途断开。
