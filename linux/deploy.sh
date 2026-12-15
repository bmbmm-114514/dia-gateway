#!/usr/bin/env bash
# Dia Proxy 一键部署脚本
# 用法:
#   bash deploy.sh              # 用 Docker（没有 Docker 时自动回退到本机 node）
#   bash deploy.sh --no-docker  # 强制用本机 node（systemd 服务）
#   bash deploy.sh --port 19198 # 改端口
set -euo pipefail

cd "$(dirname "$0")"

PORT_CLI=""
USE_DOCKER="auto"
while [ $# -gt 0 ]; do
  case "$1" in
    --no-docker) USE_DOCKER="no" ;;
    --port) shift; PORT_CLI="${1:-}" ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 1 ;;
  esac
  shift || true
done

log()  { printf '\033[1;34m[deploy]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[warn]\033[0m %s\n' "$*"; }
die()  { printf '\033[1;31m[error]\033[0m %s\n' "$*" >&2; exit 1; }

need() { command -v "$1" >/dev/null 2>&1 || die "缺少命令: $1"; }
rand_hex() { if command -v openssl >/dev/null 2>&1; then openssl rand -hex 16; else head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n'; fi; }

# ---------- 1. .env ----------
if [ ! -f .env ]; then
  log "生成 .env（随机密码）"
  cp .env.example .env
  PASS=$(rand_hex)
  USER_=${SUDO_USER:-${USER:-admin}}
  sed -i "s/^DIA_ADMIN_PASS=.*/DIA_ADMIN_PASS=${PASS}/" .env
  sed -i "s/^DIA_ADMIN_USER=.*/DIA_ADMIN_USER=admin/" .env
fi
if [ -n "$PORT_CLI" ]; then
  sed -i "s/^PORT=.*/PORT=${PORT_CLI}/" .env
fi
# shellcheck disable=SC1091
set -a; . ./.env; set +a
PORT="${PORT:-19198}"
DIA_BIND_IP="${DIA_BIND_IP:-127.0.0.1}"
DIA_ADMIN_USER="${DIA_ADMIN_USER:-admin}"
DIA_ADMIN_PASS="${DIA_ADMIN_PASS:-}"
DIA_PROXY="${DIA_PROXY:-}"

[ -n "$DIA_ADMIN_PASS" ] || warn "DIA_ADMIN_PASS 为空：管理页和 API 将不做任何鉴权！"

mkdir -p data

# ---------- 2. 选择部署方式 ----------
if [ "$USE_DOCKER" = "auto" ]; then
  if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then USE_DOCKER="yes"; else USE_DOCKER="no"; fi
fi

if [ "$USE_DOCKER" = "yes" ]; then
  need docker
  log "用 Docker 启动（端口 ${DIA_BIND_IP}:${PORT}）"
  if docker compose version >/dev/null 2>&1; then
    DC="docker compose"
  elif command -v docker-compose >/dev/null 2>&1; then
    DC="docker-compose"
  else
    die "找到 docker 但没有 docker compose / docker-compose，可用 --no-docker"
  fi
  $DC build
  $DC up -d
  sleep 1
  $DC ps || true
else
  # ---------- 本机 node + systemd ----------
  need node
  NODE_MAJOR=$(node -v | sed 's/^v//; s/\..*//')
  [ "$NODE_MAJOR" -ge 18 ] || die "需要 Node.js >= 18，当前 $(node -v)"
  log "用本机 Node $(node -v) 启动"
  mkdir -p /var/lib/dia-proxy 2>/dev/null || true
  APP_DIR="$(pwd)"
  DATA_DIR="${DIA_DATA_DIR:-$APP_DIR/data}"
  export PORT DIA_BIND_IP DIA_PROXY DIA_ADMIN_USER DIA_ADMIN_PASS DIA_API_KEY

  if command -v systemctl >/dev/null 2>&1 && [ "$(id -u)" = "0" ]; then
    cat > /etc/systemd/system/dia-proxy.service <<UNIT
[Unit]
Description=Dia Proxy (Watchtower -> OpenAI/Anthropic compatible)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=${APP_DIR}
EnvironmentFile=${APP_DIR}/.env
Environment=PORT=${PORT}
Environment=DIA_STATE=${DATA_DIR}/state.json
Environment=DIA_ACCOUNTS=${DATA_DIR}/accounts.json
Environment=DIA_ADMIN_HTML=${APP_DIR}/admin.html
ExecStart=$(command -v node) ${APP_DIR}/server.mjs
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
UNIT
    systemctl daemon-reload
    systemctl enable dia-proxy >/dev/null 2>&1 || true
    systemctl restart dia-proxy
    sleep 1
    systemctl --no-pager --lines=5 status dia-proxy | head -12 || true
  else
    # 非 root 或没有 systemd：直接后台跑，记录 pid
    log "没有 root/systemd，用 nohup 后台运行（日志 data/server.log，pid data/server.pid）"
    pkill -f "${APP_DIR}/server.mjs" 2>/dev/null || true
    PORT="$PORT" DIA_STATE="$DATA_DIR/state.json" DIA_ACCOUNTS="$DATA_DIR/accounts.json" \
      DIA_ADMIN_HTML="$APP_DIR/admin.html" \
      nohup node "$APP_DIR/server.mjs" >> "$DATA_DIR/server.log" 2>&1 &
    echo $! > "$DATA_DIR/server.pid"
    sleep 1
  fi
fi

# ---------- 3. 汇总 ----------
echo
log "部署完成"
if [ "$DIA_BIND_IP" = "127.0.0.1" ]; then
  BASE="http://127.0.0.1:${PORT}"
else
  IP=$(hostname -I 2>/dev/null | awk '{print $1}'); BASE="http://${IP:-127.0.0.1}:${PORT}"
fi
cat <<INFO
  管理页:  ${BASE}/admin   （用户 ${DIA_ADMIN_USER} / 密码 ${DIA_ADMIN_PASS:-<未设置>}）
  API:     ${BASE}/v1
  模型:    claude-opus-5-5 / claude-opus-5 / claude-opus-4-8 / claude-opus-4-6
           / claude-sonnet-5-5 / claude-sonnet-5 / claude-haiku-5-5
  数据:    $( [ "$USE_DOCKER" = "yes" ] && echo "$(pwd)/data" || echo "${DATA_DIR:-$(pwd)/data}" )
  Proxy:   ${DIA_PROXY:-(direct)}
INFO
echo "  健康检查: curl -s ${BASE}/health"
curl -s -m 3 "${BASE}/health" || warn "健康检查没通，看日志（docker logs dia-proxy 或 data/server.log）"
echo
