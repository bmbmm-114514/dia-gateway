# Dia Proxy (Linux / Docker)

Dia 浏览器 AI 反代（OpenAI / Anthropic 兼容），多账号 + Web 管理页，单文件 Node 服务（仅用标准库，无需 npm install）。

## 一键部署

```bash
bash deploy.sh                # 自动选择：有 Docker 用 docker compose；否则用本机 node（root 时注册 systemd）
bash deploy.sh --port 19198   # 指定端口
bash deploy.sh --no-docker    # 强制用本机 node
```

首次运行会生成 `.env`（随机管理密码）。部署完成后访问 `http://127.0.0.1:<PORT>/admin`。

也可以手动：

```bash
cp .env.example .env && vi .env
docker compose up -d --build
# 或：node server.mjs
```

需要 Node.js ≥ 18，或 Docker。

## 环境变量（.env）

| 变量 | 默认 | 说明 |
|---|---|---|
| `PORT` | `19198` | 监听端口 |
| `DIA_BIND_IP` | `0.0.0.0`（脚本默认写 `127.0.0.1`） | 监听地址 |
| `DIA_PROXY` | 空（直连） | 上游 HTTP 代理，如 `http://127.0.0.1:7890` |
| `DIA_ADMIN_USER` | `admin` | 管理页用户名 |
| `DIA_ADMIN_PASS` | 空 = 不鉴权 | 管理页/API 密码（deploy.sh 自动生成随机值） |
| `DIA_API_KEY` | 空 | 可选，纯 API key（与 ADMIN_PASS 并列有效） |
| `DIA_STATE` | `/data/state.json` | 旧单账号状态（自动迁移） |
| `DIA_ACCOUNTS` | `/data/accounts.json` | 多账号存储（含 `poll` 轮询开关） |
| `DIA_ACCOUNT_POLL` | 空（关闭） | 设为 `1` 时首次启动默认开启账号轮询（之后以管理页开关为准） |

> DIA_PROXY 留空 = 直连；直连出口若被 Cloudflare 403/470，就填一个能访问 Dia 的 HTTP 代理（可填 docker 宿主机上的代理，如 `http://172.17.0.1:7890`）。

## 接口

- `GET /v1/models`
- `POST /v1/chat/completions`（OpenAI，支持 stream）
- `POST /v1/messages`（Anthropic，支持 stream）
- `GET /health`（免鉴权）
- `GET /admin` 管理页（多账号：Atlassian 登录或粘贴 JSON 导入、切换、删除、刷新 token、测试对话、试用额度）
- `GET/POST /admin/api/usage` 当前账号试用额度（POST /subscription/v2/usage）：`tier`、`usedPercent`、`limitPercent`、`periodEndsAt`、`overallEndsAt`
- `POST /admin/api/poll` `{enabled: true|false}` 开关账号轮询（开启后每个对话请求按顺序轮流使用所有账号）
- `GET /admin/api/brake` / `POST /admin/api/brake/clear` 上游风控冷却状态（按账号隔离）/ 手动清除冷却
- `GET /admin/api/update` 检查 GitHub Releases 是否有新版本（`?force=1` 强制刷新）
- `GET /admin/api/export` 导出全部账号 JSON（`{current, poll, accounts}`，与导入格式一致，可用于迁移到另一台机器/安卓 App）

鉴权：`Authorization: Bearer <DIA_ADMIN_PASS>` / `x-api-key: <DIA_ADMIN_PASS>` / HTTP Basic，或 `DIA_API_KEY`。

## 反向代理

`nginx-example.conf` 是一个最小 HTTPS 反代示例（把域名 443 反代到 127.0.0.1:19198）。

## 本地数据

`data/state.json`、`data/accounts.json`（Docker 挂载 `./data:/data`）——含 token，别提交到 git。
