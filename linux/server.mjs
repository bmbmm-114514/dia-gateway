#!/usr/bin/env node
/**
 * Dia -> OpenAI / Anthropic 兼容反代（单文件，仅用 Node 标准库）
 *
 * 协议来源：Zey0829/magpie-dia (MIT) 的 Watchtower 实现 + 我们自己的验证
 *   - 请求: nonce(12) || ChaCha20-Poly1305(plaintext, key, nonce, AAD_req)
 *   - 响应: base64( nonce(12) || ChaCha20-Poly1305(json, key, nonce, AAD_resp) )
 *   - key: SHA256(P-256 ECDH shared secret)
 */
import http from "node:http";
import crypto from "node:crypto";
import fs from "node:fs";
import { rawRequest, readBodyAll } from "./rawhttp.mjs";
import { loadAccounts, saveAccounts, emailFromToken, expFromToken, parseCallback, stateFromRedirect } from "./account.mjs";

// ---------------- config ----------------
const VERSION = "1.12";
const UPDATE_REPO = process.env.DIA_UPDATE_REPO || "bmbmm-114514/dia-gateway";
const PORT = Number(process.env.PORT || 19198);
const BIND_HOST = process.env.DIA_BIND_IP || "0.0.0.0";
const PROXY_URL = process.env.DIA_PROXY || "";   // 空 = 直连；如 http://127.0.0.1:7890 或 http://172.17.0.1:7890
const STATE_PATH = process.env.DIA_STATE || "/data/state.json";
const ACCOUNTS_PATH = process.env.DIA_ACCOUNTS || STATE_PATH.replace(/state\.json$/, "accounts.json");
const ADMIN_HTML_PATH = process.env.DIA_ADMIN_HTML || "/app/admin.html";
const API_KEY = process.env.DIA_API_KEY || "";   // 如果设置，请求需带 Authorization: Bearer <key>
const ADMIN_USER = process.env.DIA_ADMIN_USER || "admin";
const ADMIN_PASS = process.env.DIA_ADMIN_PASS || "";   // 空 = 不启用鉴权（仅建议本机监听时）

const ACCOUNT_ORIGIN = "https://account.diabrowser.engineering";
const API_ORIGIN = "https://ai-service.diabrowser.engineering";
const CHAT_PATH = "/claude/messages";
const KEY_PATH = "/key-exchange";

const CLIENT_VERSION = "Dia Windows 1.10.1 (2)";
const CHROME_VERSION = "158";
const UA = `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${CHROME_VERSION}.0.0.0 Safari/537.36`;
const ANTHROPIC_VERSION = "2023-06-01";
const ANTHROPIC_BETA = "claude-code-20250219,interleaved-thinking-2025-05-14,web-search-2025-03-05,thinking-token-count-2026-05-13,tool-search-tool-2025-10-19,effort-2025-11-24";

const LABEL = Buffer.from("ai-watchtower/e2e/v1", "utf8");
const NONCE_LEN = 12;
const CONTEXT_LEN = 16;
const TAG_LEN = 16;

const MODELS = [
  { id: "claude-opus-5-5",    context: 200000, output: 32000 },
  { id: "claude-opus-5",      context: 200000, output: 32000 },
  { id: "claude-opus-4-8",    context: 200000, output: 32000 },
  { id: "claude-opus-4-6",    context: 200000, output: 32000 },
  { id: "claude-sonnet-5-5",  context: 200000, output: 16384 },
  { id: "claude-sonnet-5",    context: 200000, output: 16384 },
  { id: "claude-haiku-5-5",   context: 200000, output: 8192 },
];
const MODEL_IDS = new Set(MODELS.map(m => m.id));

// ---------------- state (multi-account) ----------------
let STORE = loadAccounts(ACCOUNTS_PATH);
// 迁移：老的单账号 state.json → accounts.json（首次启动时）
try {
  if ((!STORE.accounts || STORE.accounts.length === 0) && fs.existsSync(STATE_PATH)) {
    const one = JSON.parse(fs.readFileSync(STATE_PATH, "utf8"));
    if (one && one.uuid) {
      if (!one.telemetryId) one.telemetryId = crypto.randomBytes(32).toString("hex");
      if (!one.email) one.email = emailFromToken(one.token);
      STORE = { current: 0, accounts: [one] };
      saveAccounts(ACCOUNTS_PATH, STORE);
      console.log("[dia-proxy] migrated state.json -> accounts.json");
    }
  }
} catch (e) { console.error("migrate state:", e.message); }

if (typeof STORE.poll !== "boolean") {
  STORE.poll = process.env.DIA_ACCOUNT_POLL === "1";
}
function getAccounts() { return STORE.accounts || []; }
function currentIndex() {
  const a = getAccounts();
  if (!a.length) return -1;
  let i = Number(STORE.current) || 0;
  if (i < 0 || i >= a.length) i = 0;
  return i;
}
function currentAccount() {
  const i = currentIndex();
  return i < 0 ? null : getAccounts()[i];
}
function persist() { saveAccounts(ACCOUNTS_PATH, STORE); }
function ensureTelemetry(acc) {
  if (!acc.telemetryId) { acc.telemetryId = crypto.randomBytes(32).toString("hex"); persist(); }
  return acc.telemetryId;
}

// 兼容老代码：STATE 指向当前账号
function STATE() { return currentAccount(); }

// ---------------- 账号轮询（round-robin） ----------------
let pollCursor = 0;
function pickAccount() {
  const list = getAccounts();
  if (!list.length) return null;
  const notCooling = list.filter(a => a && !accountCooling(a));
  if (!notCooling.length) {
    // 全部账号都在冷却：抛出首个冷却提示（不再向上游发请求）
    const first = list.find(a => a && brakeCheck(a.uuid));
    const bm = brakeCheck(list[0].uuid) || "所有账号均处于上游风控冷却中";
    throw new Error(bm);
  }
  if (!STORE.poll) {
    const cur = currentAccount();
    if (cur && !accountCooling(cur)) return cur;
    return notCooling[0];
  }
  const usable = notCooling.filter(a => a.token || a.refreshToken);
  if (!usable.length) return notCooling[0];
  const pos = pollCursor % usable.length;
  pollCursor = (pos + 1) % usable.length;
  return usable[pos];
}

// ---------------- device signature ----------------
function devIdHeader(skHex, uuid, pkHex) {
  const ts = Date.now();
  const msg = Buffer.from(`${uuid}|${ts}`);
  const sk = crypto.createPrivateKey({
    key: Buffer.concat([Buffer.from("302e020100300506032b657004220420", "hex"), Buffer.from(skHex, "hex")]),
    format: "der", type: "pkcs8",
  });
  const sig = crypto.sign(null, msg, sk).toString("hex");
  const tsHex = Buffer.from(String(ts), "utf8").toString("hex");
  const inner = `${tsHex}|${sig}|${pkHex}`;
  const b64 = Buffer.from(inner, "utf8").toString("base64");
  return { header: `${uuid}:${b64}`, blob: b64, ts };
}
function signedBlob(acc) {
  const a = acc || STATE();
  if (!a) throw new Error("还没有账号：请先通过邮箱登录添加账号");
  return devIdHeader(a.sk_hex, a.uuid, a.pk_hex).blob;
}

// ---------------- raw HTTP over proxy ----------------
function hdrs(lower, v) { /* placeholder unused */ }

async function httpCall(host, method, path, headers, body) {
  // headers in our code are lowercase keys; rawRequest sends as-is. CF expects normal casing but accepts lowercase
  const h = {};
  for (const [k, v] of Object.entries(headers || {})) { if (v !== undefined && v !== null) h[k] = v; }
  const r = await rawRequest(PROXY_URL, host, method, path, h, body ? Buffer.from(body) : null);
  return r;
}

function readResp(r) {
  // 长思考模型（opus）一次响应可能要好几分钟，读超时给足 10 分钟
  return readBodyAll(r.body, 600000);
}

// cookie jar: per-host __cf_bm
const cookies = new Map(); // host -> Set of "name=value"
function cookieHeader(host) {
  const s = cookies.get(host);
  return s && s.size ? Array.from(s).join("; ") : undefined;
}
function storeCookies(host, setCookie) {
  if (!setCookie) return;
  const arr = Array.isArray(setCookie) ? setCookie : [setCookie];
  if (!cookies.has(host)) cookies.set(host, new Set());
  const set = cookies.get(host);
  for (const c of arr) {
    const kv = String(c).split(";")[0].trim();
    if (!kv) continue;
    const name = kv.split("=")[0];
    for (const old of Array.from(set)) if (old.split("=")[0] === name) set.delete(old);
    set.add(kv);
  }
}

// ---------------- 上游风控冷却闸（Brake，按账号隔离） ----------------
// 470/429 分两类：
//   suspicious_activity（账号被标记/封号）→ 只冷却该账号，其他账号照常可用
//   counterabuse（传输层/频率风控）→ 只冷却该账号（其他账号仍可试）
//   403 Cloudflare（出口 IP 被封）→ 全局短冷却
// 登录接口（无账号）用独立 key "login"，不连坐已有账号。
const BRAKE_PATH = ACCOUNTS_PATH.replace(/accounts\.json$/, "brake.json");
const BRAKE_COOLDOWN = {
  counterabuse: 10 * 60_000,
  banned: 60 * 60_000,   // suspicious_activity
  blocked: 3 * 60_000,   // Cloudflare 403
};
let BRAKE = loadBrake();

function loadBrake() {
  try {
    const j = JSON.parse(fs.readFileSync(BRAKE_PATH, "utf8"));
    if (j && typeof j === "object") {
      return { entries: (j.entries && typeof j.entries === "object") ? j.entries : {} };
    }
  } catch {}
  return { entries: {} };
}
function saveBrake() {
  try { fs.writeFileSync(BRAKE_PATH, JSON.stringify(BRAKE)); } catch (e) { console.error("[dia-proxy] save brake:", e.message); }
}
function isAbuseText(text) {
  const low = String(text || "").toLowerCase();
  return low.includes("counterabuse") || low.includes("suspicious_activity");
}
function isCloudflareText(text) {
  const low = String(text || "").toLowerCase();
  return low.includes("attention required") || low.includes("just a moment") || low.includes("cf-error") || low.includes("cloudflare");
}
function brakeClassify(status, text) {
  const low = String(text || "").toLowerCase();
  if (status === 403 && isCloudflareText(low)) return "blocked";
  // 上游 470/429 的 body 是 {"code":"suspicious_activity","message":"request blocked by counterabuse"}：
  // code 字段永远是 suspicious_activity，真正区分两类的是 message：
  //   message 含 counterabuse（频率/传输层判定）→ 短冷却，不是账号被封；
  //   含 account_mining / ai_farming / brute_forcing / bot_identity 等才是账号级封禁。
  if (low.includes("counterabuse")) return "counterabuse";
  if (low.includes("account_mining") || low.includes("ai_farming") || low.includes("brute_forcing") || low.includes("bot_identity")) return "banned";
  if (low.includes("suspicious_activity")) return "banned";
  return "counterabuse";
}
function brakeEntryActive(key) {
  const e = BRAKE.entries[key];
  if (!e || !e.until) return null;
  const now = Date.now();
  if (now < e.until) return e;
  delete BRAKE.entries[key];
  saveBrake();
  return null;
}
function brakeRemainingMs(key) {
  const e = brakeEntryActive(key);
  return e ? e.until - Date.now() : 0;
}
function brakeMessageFor(kind, ms) {
  const sec = Math.ceil(ms / 1000);
  const t = sec >= 60 ? `${Math.ceil(sec / 60)} 分钟` : `${sec} 秒`;
  if (kind === "banned") {
    return `该账号被上游反滥用标记（suspicious_activity）：已暂停使用该账号约 ${t}（其他账号不受影响；可换账号或稍后再试）`;
  }
  if (kind === "blocked") {
    return `出口被 Cloudflare 拦截（403）：已暂停请求约 ${t}，建议换节点后再试`;
  }
  return `该账号刚触发上游反滥用风控（470/429 counterabuse，频率/传输层判定，不是封号）：已暂停使用该账号约 ${t}（其他账号不受影响；可换账号/节点，别连续重试）`;
}
/** 检查某个 key（账号 uuid 或 "login"）是否在冷却中；全局 403 冷却对所有 key 生效。返回提示或 null。 */
function brakeCheck(key) {
  const g = brakeEntryActive("__global__");
  if (g) return brakeMessageFor(g.kind, g.until - Date.now());
  const k = key || "login";
  const e = brakeEntryActive(k);
  if (e) return brakeMessageFor(e.kind, e.until - Date.now());
  return null;
}
function brakeTrip(text, status, key) {
  const kind = brakeClassify(status, text);
  const k = kind === "blocked" ? "__global__" : (key || "login");
  const now = Date.now();
  const prev = BRAKE.entries[k];
  let hits = (prev && prev.until && now < prev.until) ? (Number(prev.hits) || 0) + 1 : 1;
  const base = BRAKE_COOLDOWN[kind] || BRAKE_COOLDOWN.counterabuse;
  const factor = hits >= 2 ? 2 : 1;
  BRAKE.entries[k] = { until: now + base * factor, kind, hits };
  saveBrake();
  console.log(`[dia-proxy] upstream abuse (${kind}) on ${k}: pause ${Math.round(base * factor / 1000)}s`);
}
function brakeNote(status, text, key) {
  if (status === 470 || status === 429 || (status === 403 && isCloudflareText(text))) {
    brakeTrip(text, status, key);
  }
}
function brakeReset(key) {
  if (!key) return;
  if (BRAKE.entries[key]) { delete BRAKE.entries[key]; saveBrake(); }
}
function brakeClear() {
  BRAKE = { entries: {} };
  saveBrake();
}
function brakeStatus() {
  const now = Date.now();
  const accounts = [];
  let any = false;
  for (const [k, e] of Object.entries(BRAKE.entries)) {
    if (!e || !e.until) continue;
    if (e.until > now) {
      any = true;
      accounts.push({ key: k, kind: e.kind, remainingMs: e.until - now, hits: e.hits || 0, message: brakeMessageFor(e.kind, e.until - now) });
    }
  }
  const g = BRAKE.entries["__global__"];
  const globalMs = g && g.until > now ? g.until - now : 0;
  return { blocked: any, globalBlocked: globalMs > 0, remainingMs: globalMs, entries: accounts, message: globalMs > 0 ? brakeMessageFor("blocked", globalMs) : (accounts[0] ? accounts[0].message : "") };
}
/** 某账号是否在冷却中（给轮询跳过用）。 */
function accountCooling(acc) {
  if (!acc) return false;
  if (brakeEntryActive("__global__")) return true;
  return !!brakeEntryActive(acc.uuid);
}

// ---------------- 自动检查更新（GitHub Releases） ----------------
let UPDATE_CACHE = { at: 0, data: null };
function cmpVer(a, b) {
  const pa = String(a || "").replace(/^v/i, "").split(/[.-]/).map(x => parseInt(x, 10) || 0);
  const pb = String(b || "").replace(/^v/i, "").split(/[.-]/).map(x => parseInt(x, 10) || 0);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d !== 0) return d > 0 ? 1 : -1;
  }
  return 0;
}
async function checkUpdate(force = false) {
  if (!force && UPDATE_CACHE.data && Date.now() - UPDATE_CACHE.at < 60 * 60 * 1000) return UPDATE_CACHE.data;
  const out = { current: VERSION, latest: "", hasUpdate: false, url: "", notes: "", error: "", checkedAt: Date.now() };
  try {
    const r = await rawRequest(PROXY_URL, "api.github.com", "GET", `/repos/${UPDATE_REPO}/releases/latest`, {
      "User-Agent": "dia-proxy/" + VERSION, "Accept": "application/vnd.github+json", "Connection": "close",
    });
    const raw = await readResp(r);
    r.destroy();
    if (r.status !== 200) throw new Error("github HTTP " + r.status);
    const j = JSON.parse(raw.toString());
    out.latest = String(j.tag_name || "").replace(/^v/i, "");
    out.url = j.html_url || `https://github.com/${UPDATE_REPO}/releases/latest`;
    out.notes = String(j.body || "").slice(0, 600);
    out.hasUpdate = cmpVer(out.latest, VERSION) > 0;
  } catch (e) {
    out.error = String(e.message || e);
  }
  UPDATE_CACHE = { at: Date.now(), data: out };
  return out;
}
setInterval(() => { checkUpdate(true).catch(() => {}); }, 6 * 60 * 60 * 1000).unref?.();
checkUpdate(false).then(u => {
  if (u.hasUpdate) console.log(`[dia-proxy] 有新版本 v${u.latest}（当前 v${VERSION}）：${u.url}`);
}).catch(() => {});

async function ensureCf(host) {
  // always: do a GET to get cf_bm if absent
  if (cookies.get(host) && cookies.get(host).size) return;
  try {
    const r = await httpCall(host, "GET", "/health", { "User-Agent": UA, "Accept": "*/*", "Connection": "close" });
    storeCookies(host, r.headers["set-cookie"]);
    await readResp(r).catch(() => {});
    r.destroy();
  } catch (e) { /* ignore */ }
}

// ---------------- account: refresh token ----------------
let refreshLock = Promise.resolve();
function refreshToken() {
  refreshLock = refreshLock.then(doRefresh, doRefresh);
  return refreshLock;
}

async function doRefresh(acc) {
  const a = acc || STATE();
  if (!a) throw new Error("no account");
  const bm = brakeCheck(a.uuid);
  if (bm) throw new Error(bm);
  const blob = signedBlob(a);
  const body = JSON.stringify({ refreshToken: a.refreshToken, deviceId: a.uuid, deviceSignature: blob });
  await ensureCf("account.diabrowser.engineering");
  const headers = {
    "Content-Type": "application/json",
    "User-Agent": UA,
    "X-Client-Version": CLIENT_VERSION,
    "X-Dia-Device-Id": `${a.uuid}:${blob}`,
    "Authorization": "Bearer " + a.token,
    "Connection": "close",
  };
  const ck = cookieHeader("account.diabrowser.engineering");
  if (ck) headers["Cookie"] = ck;
  const r = await httpCall("account.diabrowser.engineering", "POST", "/signin/refreshToken", headers, body);
  storeCookies("account.diabrowser.engineering", r.headers["set-cookie"]);
  const raw = await readResp(r);
  r.destroy();
  if (r.status !== 200) {
    const rt = raw.toString();
    brakeNote(r.status, rt, a.uuid);
    throw new Error(`refreshToken HTTP ${r.status}: ${rt.slice(0,200)}`);
  }
  const j = JSON.parse(raw.toString());
  const res = j.result || j;
  a.token = res.token;
  if (res.refreshToken) a.refreshToken = res.refreshToken;
  if (res.userID) a.userID = res.userID;
  if (!a.email) a.email = emailFromToken(a.token);
  brakeReset(a.uuid);
  persist();
  return a.token;
}

function tokenExp(acc) {
  const a = acc || STATE();
  return expFromToken(a && a.token);
}

async function ensureToken(acc) {
  const a = acc || STATE();
  if (!a) throw new Error("no account configured");
  if (!a.token || Date.now() > tokenExp(a) - 5 * 60 * 1000) {
    await doRefresh(a);
  }
  return a.token;
}

// ---------------- key-exchange ----------------
const sessionCaches = new Map(); // fp -> { key, kms, at }

function fp(s) { return crypto.createHash("sha256").update(s).digest("hex").slice(0, 16); }

function buildReqAad(ctx, path) {
  const u64 = (n) => { const b = Buffer.alloc(8); b.writeBigUInt64BE(BigInt(n)); return b; };
  const lp = (b) => Buffer.concat([u64(b.length), b]);
  return Buffer.concat([
    LABEL, Buffer.from([0, 0]), ctx,
    lp(Buffer.from("POST")), lp(Buffer.from(path)),
    Buffer.alloc(16), lp(Buffer.from("body")),
  ]);
}
function buildRespAad(ctx, path, seq, status, event, sse = true) {
  const u64 = (n) => { const b = Buffer.alloc(8); b.writeBigUInt64BE(BigInt(n)); return b; };
  const lp = (b) => Buffer.concat([u64(b.length), b]);
  let ev = String(event || "");
  if (sse && !ev.startsWith("sse:")) ev = "sse:" + ev;
  return Buffer.concat([
    LABEL, Buffer.from([0, 1]), ctx,
    lp(Buffer.from("POST")), lp(Buffer.from(path)),
    u64(seq), lp(Buffer.from(String(status))), lp(Buffer.from(ev)),
  ]);
}
function seal(key, nonce, plaintext, aad) {
  const c = crypto.createCipheriv("chacha20-poly1305", key, nonce, { authTagLength: TAG_LEN });
  c.setAAD(aad, { plaintextLength: plaintext.length });
  const ct = Buffer.concat([c.update(plaintext), c.final()]);
  return Buffer.concat([ct, c.getAuthTag()]);
}
function open(key, nonce, sealed, aad) {
  const ct = sealed.subarray(0, sealed.length - TAG_LEN);
  const tag = sealed.subarray(sealed.length - TAG_LEN);
  const d = crypto.createDecipheriv("chacha20-poly1305", key, nonce, { authTagLength: TAG_LEN });
  d.setAAD(aad, { plaintextLength: ct.length });
  d.setAuthTag(tag);
  return Buffer.concat([d.update(ct), d.final()]);
}
function sealBody(plaintext, key, ctx, path) {
  const nonce = crypto.randomBytes(NONCE_LEN);
  const blk = seal(key, nonce, Buffer.from(plaintext), buildReqAad(ctx, path));
  return Buffer.concat([nonce, blk]);
}

async function ensureSessionKey(acc) {
  const a = acc || STATE();
  const bm = brakeCheck(a.uuid);
  if (bm) throw new Error(bm);
  const tok = await ensureToken(a);
  const f = fp(tok + "|" + a.uuid);
  const cached = sessionCaches.get(f);
  if (cached && Date.now() - cached.at < 20 * 60 * 1000) return cached;

  const ecdh = crypto.createECDH("prime256v1");
  ecdh.generateKeys();
  const pub65 = ecdh.getPublicKey(); // 65-byte uncompressed

  await ensureCf("ai-service.diabrowser.engineering");
  const headers = {
    "Content-Type": "application/json",
    "Authorization": "Bearer " + tok,
    "User-Agent": UA,
    "X-Client-Version": CLIENT_VERSION,
    "X-Dia-Device-Id": devIdHeader(a.sk_hex, a.uuid, a.pk_hex).header,
    "Connection": "close",
  };
  const ck = cookieHeader("ai-service.diabrowser.engineering");
  if (ck) headers["Cookie"] = ck;
  const body = JSON.stringify({ clientPublicKey: pub65.toString("base64") });
  const r = await httpCall("ai-service.diabrowser.engineering", "POST", KEY_PATH, headers, body);
  storeCookies("ai-service.diabrowser.engineering", r.headers["set-cookie"]);
  const raw = await readResp(r);
  r.destroy();
  if (r.status !== 200) {
    const kt = raw.toString();
    brakeNote(r.status, kt, a.uuid);
    throw new Error(`key-exchange HTTP ${r.status}: ${kt.slice(0,200)}`);
  }
  const kx = JSON.parse(raw.toString());
  let sp = Buffer.from(kx.serverEphemeralPublicKey, "base64");
  if (sp.length === 64) sp = Buffer.concat([Buffer.from([4]), sp]);
  const shared = ecdh.computeSecret(sp);
  const key = crypto.createHash("sha256").update(shared).digest();
  const entry = { key, kms: kx.encryptedSharedSecret, at: Date.now() };
  sessionCaches.set(f, entry);
  return entry;
}

// ---------------- chat call ----------------
function defaultPayload(model, messages, extra = {}, acc = null) {
  const known = MODELS.find(m => m.id === model) || MODELS[0];
  let maxTok = Number(extra.max_tokens) > 0 ? Number(extra.max_tokens) : known.output;
  if (maxTok > known.output) maxTok = known.output;
  const payload = {
    model,
    max_tokens: maxTok,
    stream: true,
    messages,
    system: extra.system,
    tools: extra.tools,
    tool_choice: extra.tool_choice,
    temperature: extra.temperature,
    stop_sequences: extra.stop_sequences,
    thinking: extra.thinking || { type: "adaptive", display: "summarized" },
    output_config: extra.output_config || { effort: "medium" },
    metadata: { user_id: JSON.stringify({ device_id: ((acc || STATE()) && (acc || STATE()).telemetryId) || "", account_uuid: "", session_id: extra.sessionId || crypto.randomUUID() }) },
    anthropic_version: "vertex-2023-10-16",
    feature: "clia",
    sub_feature: "chat",
    qos: "user_blocking",
  };
  for (const k of Object.keys(payload)) if (payload[k] === undefined) delete payload[k];
  return payload;
}

async function callDia(payloadObj, acc) {
  const a = acc || STATE();
  const bm = brakeCheck(a.uuid);
  if (bm) throw new Error(bm);
  const tok = await ensureToken(a);
  const s = await ensureSessionKey(a);
  const ctx = crypto.randomBytes(CONTEXT_LEN);
  const plain = Buffer.from(JSON.stringify(payloadObj), "utf8");
  const wire = sealBody(plain, s.key, ctx, CHAT_PATH);
  const headers = {
    "Content-Type": "application/octet-stream",
    "Authorization": "Bearer " + tok,
    "User-Agent": UA,
    "X-Client-Version": CLIENT_VERSION,
    "Anthropic-Version": ANTHROPIC_VERSION,
    "Anthropic-Beta": ANTHROPIC_BETA,
    "x-bcny-message-id": crypto.randomUUID().toUpperCase(),
    "x-bcny-session-id": crypto.randomUUID().toUpperCase(),
    "x-bcny-dlp-resource-reporting": "1",
    "x-bcny-dlp-resource-reporting-version": "2",
    "x-bcny-encryption-context": "v1:" + ctx.toString("base64url"),
    "x-server-data-encrypted": s.kms,
    "X-Dia-Device-Id": devIdHeader(a.sk_hex, a.uuid, a.pk_hex).header,
    "sec-fetch-site": "none", "sec-fetch-mode": "no-cors", "sec-fetch-dest": "empty",
    "priority": "u=4, i",
    "Accept": "*/*",
    "Connection": "close",
  };
  const tr = crypto.randomBytes(16).toString("hex");
  headers["traceparent"] = `00-${tr}-${tr.slice(0,16)}-01`;
  const ck = cookieHeader("ai-service.diabrowser.engineering");
  if (ck) headers["Cookie"] = ck;

  const r = await httpCall("ai-service.diabrowser.engineering", "POST", CHAT_PATH, headers, wire);
  storeCookies("ai-service.diabrowser.engineering", r.headers["set-cookie"]);
  if (r.status !== 200) {
    const raw = await readResp(r);
    r.destroy();
    let text = raw.toString();
    try {
      const rr = Buffer.from(text.trim(), "base64");
      if (rr.length > NONCE_LEN + TAG_LEN && !/^\s*[{[]/.test(text)) {
        const nonce = rr.subarray(0, 12), sealed = rr.subarray(12);
        // 错误体的事件名是 "body"（不带 sse: 前缀），seq 试 0/1
        let decoded = false;
        for (const sse of [false, true]) {
          for (const seq of [0, 1]) {
            try {
              const aad = buildRespAad(ctx, CHAT_PATH, seq, String(r.status), "body", sse);
              text = open(s.key, nonce, sealed, aad).toString("utf8");
              decoded = true;
              break;
            } catch {}
          }
          if (decoded) break;
        }
      }
    } catch {}
    brakeNote(r.status, text, a.uuid);
    throw new Error(`dia HTTP ${r.status}: ${text.slice(0, 400)}`);
  }
  brakeReset(a.uuid);
  return { r, key: s.key, ctx };
}

// 解析 SSE 流（返回对象：async iterator of {event, json}）
function eventStream(bodyEv) {
  const queue = [];
  let ended = false, err = null, wake = null;
  bodyEv.on("data", (c) => { queue.push(Buffer.from(c)); if (wake) { wake(); wake = null; } });
  bodyEv.on("end", () => { ended = true; if (wake) { wake(); wake = null; } });
  bodyEv.on("error", (e) => { err = e; if (wake) { wake(); wake = null; } });
  return {
    [Symbol.asyncIterator]() {
      return {
        async next() {
          while (queue.length === 0 && !ended && !err) {
            await new Promise((r) => { wake = r; });
          }
          if (err) throw err;
          if (queue.length) return { value: queue.shift(), done: false };
          return { value: undefined, done: true };
        },
      };
    },
  };
}

async function* iterateEvents(bodyEv, key, ctx) {
  let buf = "";
  let seq = 0;
  let lastEvent = "";
  for await (const chunk of eventStream(bodyEv)) {
    buf += chunk.toString("utf8");
    for (;;) {
      const m = /\r?\n\r?\n/.exec(buf);
      if (!m) break;
      const block = buf.slice(0, m.index);
      buf = buf.slice(m.index + m[0].length);
      let event = lastEvent, data = "";
      lastEvent = "";
      for (const line of block.split(/\r?\n/)) {
        if (line.startsWith("event:")) { event = line.slice(6).trim(); lastEvent = event; }
        else if (line.startsWith("data:")) data += line.slice(5).trim();
      }
      if (!data) continue;
      if (data === "[DONE]") continue;
      let pt;
      try {
        const raw = Buffer.from(data, "base64");
        if (raw.length < NONCE_LEN + TAG_LEN) throw new Error("short");
        const nonce = raw.subarray(0, NONCE_LEN);
        const sealed = raw.subarray(NONCE_LEN);
        const aad = buildRespAad(ctx, CHAT_PATH, seq, "200", event || "message");
        pt = open(key, nonce, sealed, aad);
      } catch (e) {
        seq += 1;
        continue;
      }
      seq += 1;
      yield { event: event || "message", json: pt.toString("utf8") };
    }
  }
}

// ---------------- HTTP layer: OpenAI <-> Anthropic ----------------
function sendJson(res, status, obj) {
  const b = Buffer.from(JSON.stringify(obj));
  res.writeHead(status, { "content-type": "application/json; charset=utf-8", "content-length": b.length });
  res.end(b);
}
function authOk(req) {
  if (!API_KEY && !ADMIN_PASS) return true;   // 都没设 = 不鉴权
  const xk = String(req.headers["x-api-key"] || "").trim();
  if (xk && ((API_KEY && xk === API_KEY) || (ADMIN_PASS && xk === ADMIN_PASS))) return true;
  const h = req.headers["authorization"] || "";
  const m = /^Bearer\s+(.+)$/i.exec(h);
  if (m) {
    const tok = m[1].trim();
    if (API_KEY && tok === API_KEY) return true;
    if (ADMIN_PASS && tok === ADMIN_PASS) return true;
    if (!API_KEY && !ADMIN_PASS) return true;
    return false;
  }
  return adminAuthOk(req);
}
function adminAuthOk(req) {
  if (!ADMIN_PASS) return true;
  const h = req.headers["authorization"] || "";
  const m = /^Basic\s+(.+)$/i.exec(h);
  if (!m) return false;
  let dec = "";
  try { dec = Buffer.from(m[1].trim(), "base64").toString("utf8"); } catch { return false; }
  const i = dec.indexOf(":");
  if (i < 0) return false;
  const user = dec.slice(0, i), pass = dec.slice(i + 1);
  const a = Buffer.from(user + "\0" + pass);
  const b = Buffer.from(ADMIN_USER + "\0" + ADMIN_PASS);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}
function sendUnauthorized(res, admin) {
  const h = { "www-authenticate": 'Basic realm="dia-proxy", charset="UTF-8"' };
  const b = Buffer.from(JSON.stringify({ error: { message: "unauthorized", type: "auth_error" } }));
  h["content-type"] = "application/json; charset=utf-8";
  h["content-length"] = b.length;
  res.writeHead(401, h);
  res.end(b);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", c => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

// OpenAI messages -> Anthropic
function openaiToAnthropic(messages) {
  const systemParts = [];
  const out = [];
  for (const m of messages || []) {
    const role = m.role;
    if (role === "system" || role === "developer") {
      if (typeof m.content === "string") systemParts.push(m.content);
      else if (Array.isArray(m.content)) systemParts.push(m.content.map(x => x.text || "").join("\n"));
      continue;
    }
    if (role === "user") {
      if (typeof m.content === "string") out.push({ role: "user", content: m.content });
      else if (Array.isArray(m.content)) {
        const blocks = m.content.map(b => {
          if (b.type === "text") return { type: "text", text: b.text };
          if (b.type === "image_url") return { type: "image", source: { type: "url", url: b.image_url?.url } };
          return b;
        });
        out.push({ role: "user", content: blocks });
      } else out.push({ role: "user", content: String(m.content ?? "") });
    } else if (role === "assistant") {
      const blocks = [];
      if (m.content) blocks.push({ type: "text", text: typeof m.content === "string" ? m.content : JSON.stringify(m.content) });
      if (Array.isArray(m.tool_calls)) {
        for (const tc of m.tool_calls) {
          let input = {};
          try { input = JSON.parse(tc.function.arguments || "{}"); } catch { input = {}; }
          blocks.push({ type: "tool_use", id: tc.id || `toolu_${crypto.randomUUID()}`, name: tc.function.name, input });
        }
      }
      if (blocks.length === 0) blocks.push({ type: "text", text: "" });
      out.push({ role: "assistant", content: blocks });
    } else if (role === "tool") {
      // OpenAI tool message -> Anthropic tool_result user block
      const last = out[out.length - 1];
      const block = { type: "tool_result", tool_use_id: m.tool_call_id, content: typeof m.content === "string" ? m.content : JSON.stringify(m.content) };
      if (last && last.role === "user" && Array.isArray(last.content) && last.content.every(b => b.type === "tool_result")) {
        last.content.push(block);
      } else {
        out.push({ role: "user", content: [block] });
      }
    }
  }
  return { system: systemParts.length ? systemParts.join("\n\n") : undefined, messages: out };
}

// Dia 上游只认固定工具名白名单，名单外的工具名会让整单请求 400
// （"Request contains an unrecognized tool"）。名单来自 magpie-dia（MIT）的反推 + 实测。
const ALLOWED_TOOLS = new Set([
  "AskUserQuestion", "Bash", "Edit", "Glob", "Grep", "PowerShell", "Read", "Skill", "Task",
  "TodoWrite", "ToolSearch", "Write", "DeferredToolPlaceholder",
  "mcp__dia-tools__fetch_web_content", "mcp__dia-tools__lookup_person", "mcp__dia-tools__open_tabs",
  "mcp__dia-tools__read_chat", "mcp__dia-tools__read_tabs", "mcp__dia-tools__search_chats",
  "mcp__dia-tools__search_dia_product_knowledge", "mcp__dia-tools__search_history",
  "mcp__dia-tools__search_web", "mcp__dia-tools__upload_artifact",
]);

/** 把工具列表过滤到上游白名单里；同时处理 tool_choice。 */
function sanitizeTools(tools, toolChoice) {
  const none = toolChoice === "none" || (toolChoice && typeof toolChoice === "object" && toolChoice.type === "none");
  if (none) return { tools: undefined, tool_choice: undefined };
  if (!Array.isArray(tools)) return { tools, tool_choice: toolChoice };
  const kept = [];
  const removed = [];
  for (const t of tools) {
    const name = String((t && t.name) || "");
    if (ALLOWED_TOOLS.has(name)) kept.push(t);
    else removed.push(name);
  }
  if (removed.length) console.log(`[dia-proxy] dropped ${removed.length} tool(s) not in upstream allowlist: ${removed.slice(0, 8).join(", ")}`);
  let tc = toolChoice;
  if (tc === "required") tc = { type: "any" };
  else if (tc === "auto") tc = undefined;
  if (tc && typeof tc === "object" && tc.type === "tool" && !kept.some(t => t.name === tc.name)) tc = undefined;
  if (kept.length === 0) return { tools: undefined, tool_choice: undefined };
  return { tools: kept, tool_choice: tc };
}

/** 修 tool_use / tool_result 配对：孤儿 tool_result 丢掉，缺结果的 tool_use 补一条错误结果。 */
function repairToolPairs(messages) {
  if (!Array.isArray(messages)) return messages;
  const out = [];
  for (let i = 0; i < messages.length; i++) {
    const msg = messages[i];
    const blocks = Array.isArray(msg && msg.content) ? msg.content : null;
    if (!blocks) { out.push(msg); continue; }
    if (msg.role === "assistant") {
      out.push(msg);
      const toolUses = blocks.filter(b => b && b.type === "tool_use");
      if (toolUses.length === 0) continue;
      const next = messages[i + 1];
      const nextBlocks = next && Array.isArray(next.content) ? next.content : [];
      const answered = new Set(nextBlocks.filter(b => b && b.type === "tool_result").map(b => String(b.tool_use_id)));
      const missing = toolUses.filter(b => !answered.has(String(b.id)));
      if (missing.length === 0) continue;
      const patch = missing.map(b => ({ type: "tool_result", tool_use_id: b.id, content: "(没有拿到这个工具的返回)", is_error: true }));
      if (next && next.role === "user" && nextBlocks.some(b => b && b.type === "tool_result")) {
        messages = messages.map((m, idx) => (idx === i + 1 ? { ...m, content: [...nextBlocks, ...patch] } : m));
      } else {
        messages = [...messages.slice(0, i + 1), { role: "user", content: patch }, ...messages.slice(i + 1)];
      }
      continue;
    }
    if (msg.role === "user" && blocks.some(b => b && b.type === "tool_result")) {
      const prev = out[out.length - 1];
      const prevIds = new Set((prev && Array.isArray(prev.content) ? prev.content : []).filter(b => b && b.type === "tool_use").map(b => String(b.id)));
      const kept = blocks.filter(b => !b || b.type !== "tool_result" || prevIds.has(String(b.tool_use_id)));
      if (kept.length === 0) continue;
      out.push({ ...msg, content: kept });
      continue;
    }
    out.push(msg);
  }
  return out;
}

function openaiToolsToAnthropic(tools) {
  if (!Array.isArray(tools)) return undefined;
  return tools.map(t => ({
    name: t.function?.name || t.name,
    description: t.function?.description || t.description || "",
    input_schema: t.function?.parameters || t.input_schema || { type: "object", properties: {} },
  })).filter(t => t.name);
}

/** 上游 claude-opus-4-6 等不支持 assistant 预填充：消息必须以 user 结尾。 */
function ensureEndsWithUser(messages) {
  if (!Array.isArray(messages) || messages.length === 0) return messages;
  const last = messages[messages.length - 1];
  if (last && last.role === "assistant") {
    return [...messages, { role: "user", content: "继续" }];
  }
  return messages;
}

/** Anthropic/Vertex 的温度范围是 0..1（OpenAI 允许 0..2），超了就会被上游 400。 */
function clampTemperature(t) {
  if (typeof t !== "number" || !Number.isFinite(t)) return undefined;
  return Math.max(0, Math.min(1, t));
}

function normalizeModel(model) {
  let m = String(model || "claude-opus-5-5").trim();
  if (m.startsWith("dia/")) m = m.slice(4);
  if (!MODEL_IDS.has(m)) m = "claude-opus-5-5";
  return m;
}


// ---------------- admin: accounts & web login ----------------
const LOGIN_SESSIONS = new Map(); // state -> { email, redirectUrl, at }

function sendHtml(res, status, html) {
  const b = Buffer.from(html);
  res.writeHead(status, { "content-type": "text/html; charset=utf-8", "content-length": b.length, "cache-control": "no-store" });
  res.end(b);
}
function adminOrigin() {
  return process.env.DIA_PUBLIC_ORIGIN || ("http://" + ((STATE() && STATE().host) || "127.0.0.1") + ":" + PORT);
}

const ADMIN_HTML = (() => { try { return fs.readFileSync(ADMIN_HTML_PATH, "utf8"); } catch { return "<h1>admin.html missing</h1>"; } })();

async function accountClientPost(host, path, payload, token, acc, brakeKey) {
  await ensureCf(host);
  const blob = acc ? signedBlob(acc) : "";
  const headers = {
    "Content-Type": "application/json",
    "User-Agent": UA,
    "X-Client-Version": CLIENT_VERSION,
  };
  if (acc) headers["X-Dia-Device-Id"] = `${acc.uuid}:${blob}`;
  if (token) headers["Authorization"] = "Bearer " + token;
  headers["Connection"] = "close";
  const ck = cookieHeader(host);
  if (ck) headers["Cookie"] = ck;
  const r = await httpCall(host, "POST", path, headers, JSON.stringify(payload));
  storeCookies(host, r.headers["set-cookie"]);
  const raw = await readResp(r);
  r.destroy();
  const text = raw.toString();
  brakeNote(r.status, text, brakeKey || (acc && acc.uuid) || "login");
  return { status: r.status, text };
}

/** POST /subscription/v2/usage —— 试用额度（trialLimit.currentSession 已用百分比）。 */
async function fetchUsage(acc) {
  const a = acc || STATE();
  if (!a) throw new Error("no account");
  const bm = brakeCheck(a.uuid);
  if (bm) throw new Error(bm);
  const token = await ensureToken(a);
  const r = await accountClientPost("account.diabrowser.engineering", "/subscription/v2/usage", {}, token, a);
  if (r.status !== 200) throw new Error(`usage HTTP ${r.status}: ${r.text.slice(0, 200)}`);
  const j = JSON.parse(r.text);
  const res = j.result && typeof j.result === "object" ? j.result : j;
  const out = {
    ok: true,
    email: a.email || emailFromToken(a.token),
    tier: "",
    usedPercent: -1,
    limitPercent: 100,
    periodStartsAt: 0,
    periodEndsAt: 0,
    overallStartsAt: 0,
    overallEndsAt: 0,
  };
  const trial = res.trialLimit;
  if (!trial || typeof trial !== "object") return out;
  out.tier = trial.tier || "";
  const overall = trial.overall || {};
  out.overallStartsAt = overall.startsAt || 0;
  out.overallEndsAt = overall.endsAt || 0;
  const sess = trial.currentSession || {};
  const period = sess.period || {};
  out.periodStartsAt = period.startsAt || 0;
  out.periodEndsAt = period.endsAt || 0;
  const lim = sess.usageLimitUnits || {};
  const used = sess.usedUnits || {};
  if (typeof lim.minorUnits === "number") out.limitPercent = lim.minorUnits;
  if (typeof used.minorUnits === "number") out.usedPercent = used.minorUnits;
  return out;
}

async function adminBeginLogin(email) {
  const bm = brakeCheck("login");
  if (bm) throw new Error(bm);
  email = String(email || "").trim();
  if (!email.includes("@")) throw new Error("需要一个邮箱");
  const r = await accountClientPost("account.diabrowser.engineering", "/signin/method?embed_flow=true&rebrand=true", { email }, "", null);
  if (r.status !== 200) throw new Error(`signin/method HTTP ${r.status}: ${r.text.slice(0,200)}`);
  const j = JSON.parse(r.text);
  const res = j.result && typeof j.result === "object" ? j.result : j;
  const methods = Array.isArray(res.methods) ? res.methods : [];
  for (const m of methods) {
    const url = m && m.sso && m.sso.redirectUrl;
    if (typeof url === "string" && url) {
      const state = stateFromRedirect(url);
      LOGIN_SESSIONS.set(state, { email, redirectUrl: url, at: Date.now() });
      return { email, state, redirectUrl: url };
    }
  }
  throw new Error("这个邮箱没有返回 SSO 跳转地址（账号未开通 Dia？）");
}

async function adminCompleteLogin(email, state, callback) {
  const bm = brakeCheck("login");
  if (bm) throw new Error(bm);
  const cb = parseCallback(callback, state || "");
  if (!cb.code) throw new Error("回调里没有 code");
  const email2 = String(email || "").trim() || (LOGIN_SESSIONS.get(cb.state) || {}).email || "";
  // 生成一个全新设备
  const ecdh = crypto.createECDH("prime256v1"); ecdh.generateKeys();
  // 用 Ed25519 密钥对生成设备（Node 内置）
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pkDer = publicKey.export({ type: "spki", format: "der" });
  const pkHex = pkDer.subarray(pkDer.length - 32).toString("hex");
  const skDer = privateKey.export({ type: "pkcs8", format: "der" });
  const skHex = skDer.subarray(skDer.length - 32).toString("hex");
  const uuid = crypto.randomUUID().toUpperCase();
  const acc = { uuid, sk_hex: skHex, pk_hex: pkHex };
  const blob = signedBlob(acc);
  acc.deviceSignature = blob;
  const body = { code: cb.code, state: cb.state, email: email2, deviceId: uuid, deviceSignature: blob };
  const r = await accountClientPost("account.diabrowser.engineering", "/signin/initialAuth?embed_flow=true", body, "", acc);
  if (r.status !== 200) {
    if (r.text.includes("sso_state_expired")) {
      throw new Error("SSO 登录已过期（约 15 分钟有效）：请重新点「1. 生成登录链接」，完成 Atlassian 登录后尽快粘贴回调地址点「2. 完成登录」");
    }
    throw new Error(`initialAuth HTTP ${r.status}: ${r.text.slice(0,200)}`);
  }
  const j = JSON.parse(r.text);
  const res = j.result || j;
  if (!res.token) throw new Error("没有拿到 token: " + r.text.slice(0,200));
  acc.token = res.token;
  acc.refreshToken = res.refreshToken || "";
  acc.userID = res.userID || "";
  acc.email = email2 || emailFromToken(res.token);
  acc.telemetryId = crypto.randomBytes(32).toString("hex");
  acc.addedAt = Date.now();
  STORE.accounts.push(acc);
  STORE.current = STORE.accounts.length - 1;
  persist();
  return { ok: true, email: acc.email, uuid: acc.uuid };
}

function adminStatus() {
  const list = getAccounts().map((a, i) => {
    const exp = expFromToken(a.token);
    return {
      index: i,
      email: a.email || emailFromToken(a.token),
      uuid: a.uuid,
      current: i === currentIndex(),
      expired: exp ? Date.now() > exp : true,
      expLeft: exp ? exp - Date.now() : null,
      hasRefresh: !!a.refreshToken,
    };
  });
  return { ok: true, accounts: list, current: currentIndex(), poll: !!STORE.poll, brake: brakeStatus() };
}

async function adminImport(obj) {
  if (!obj || typeof obj !== "object") throw new Error("需要 JSON 对象");
  // 支持各种形式：{#state.json}, {accounts:[...]}, 或单个账号
  const items = Array.isArray(obj.accounts) ? obj.accounts : Array.isArray(obj) ? obj : [obj];
  let added = 0;
  for (const it of items) {
    if (!it || !it.uuid || !it.sk_hex || !it.pk_hex) continue;
    if (!it.token && !it.refreshToken) continue;
    if (!it.email) it.email = emailFromToken(it.token || "");
    if (!it.telemetryId) it.telemetryId = crypto.randomBytes(32).toString("hex");
    STORE.accounts.push(it);
    added++;
  }
  if (!added) throw new Error("JSON 里没有可用账号（需要 uuid/sk_hex/pk_hex/token 或 refreshToken）");
  STORE.current = STORE.accounts.length - 1;
  persist();
  return { ok: true, added, current: STORE.current };
}

async function handleAdmin(req, res, path, method) {
  const u = new URL(req.url, "http://x");
  if (method === "GET" && (path === "/admin" || path === "/admin/")) {
    return sendHtml(res, 200, ADMIN_HTML);
  }
  if (method === "GET" && path === "/admin/api/status") {
    return sendJson(res, 200, adminStatus());
  }
  if (method === "POST" && path === "/admin/api/select") {
    const b = JSON.parse((await readBody(req)).toString() || "{}");
    const i = Number(b.index);
    if (!(i >= 0 && i < getAccounts().length)) return sendJson(res, 400, { ok: false, error: "bad index" });
    STORE.current = i; persist();
    return sendJson(res, 200, { ok: true, current: i });
  }
  if (method === "POST" && path === "/admin/api/delete") {
    const b = JSON.parse((await readBody(req)).toString() || "{}");
    const i = Number(b.index);
    if (!(i >= 0 && i < getAccounts().length)) return sendJson(res, 400, { ok: false, error: "bad index" });
    STORE.accounts.splice(i, 1);
    if (STORE.current >= STORE.accounts.length) STORE.current = Math.max(0, STORE.accounts.length - 1);
    persist();
    return sendJson(res, 200, { ok: true });
  }
  if (method === "POST" && path === "/admin/api/refresh") {
    try {
      const a = currentAccount();
      if (!a) throw new Error("no account");
      await doRefresh(a);
      return sendJson(res, 200, { ok: true, expLeft: expFromToken(a.token) - Date.now() });
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  if (method === "POST" && path === "/admin/api/login/begin") {
    try {
      const b = JSON.parse((await readBody(req)).toString() || "{}");
      const r = await adminBeginLogin(b.email);
      return sendJson(res, 200, { ok: true, ...r });
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  if (method === "POST" && path === "/admin/api/login/complete") {
    try {
      const b = JSON.parse((await readBody(req)).toString() || "{}");
      const r = await adminCompleteLogin(b.email, b.state, b.callback);
      return sendJson(res, 200, r);
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  if ((method === "GET" || method === "POST") && path === "/admin/api/usage") {
    try {
      return sendJson(res, 200, await fetchUsage(currentAccount()));
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  if (method === "GET" && path === "/admin/api/export") {
    return sendJson(res, 200, {
      ok: true,
      current: currentIndex(),
      poll: !!STORE.poll,
      accounts: getAccounts().map(a => ({ ...a })),
    });
  }
  if (method === "GET" && path === "/admin/api/update") {
    try {
      const force = u.searchParams.get("force") === "1";
      return sendJson(res, 200, { ok: true, ...(await checkUpdate(force)) });
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  if (method === "GET" && path === "/admin/api/brake") {
    return sendJson(res, 200, { ok: true, ...brakeStatus() });
  }
  if (method === "POST" && path === "/admin/api/brake/clear") {
    brakeClear();
    return sendJson(res, 200, { ok: true, ...brakeStatus() });
  }
  if (method === "POST" && path === "/admin/api/poll") {
    try {
      const b = JSON.parse((await readBody(req)).toString() || "{}");
      STORE.poll = !!b.enabled;
      pollCursor = 0;
      persist();
      return sendJson(res, 200, { ok: true, poll: STORE.poll });
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  if (method === "POST" && path === "/admin/api/import") {
    try {
      const b = JSON.parse((await readBody(req)).toString() || "{}");
      const r = await adminImport(b);
      return sendJson(res, 200, r);
    } catch (e) { return sendJson(res, 500, { ok: false, error: String(e.message || e) }); }
  }
  return sendJson(res, 404, { ok: false, error: "unknown admin api" });
}

// ---------------- routes ----------------
const server = http.createServer(async (req, res) => {
  try {
    const u = new URL(req.url, "http://x");
    const path = u.pathname;

    if (req.method === "GET" && path === "/health") {
      return sendJson(res, 200, { ok: true, service: "dia-proxy", port: PORT });
    }
    if (!authOk(req)) return sendUnauthorized(res);
    if (path === "/admin" || path === "/admin/" || path.startsWith("/admin/api/")) {
      return handleAdmin(req, res, path, req.method);
    }
    if (req.method === "GET" && (path === "/" || path === "/v1")) {
      const b = Buffer.from(JSON.stringify({
        service: "dia-proxy",
        endpoints: ["/v1/models", "/v1/chat/completions", "/v1/messages", "/health", "/admin"],
        models: MODELS.map(m => m.id),
      }, null, 2));
      res.writeHead(200, { "content-type": "application/json; charset=utf-8", "content-length": b.length });
      return res.end(b);
    }

    if (req.method === "GET" && (path === "/v1/models" || path === "/models")) {
      const data = MODELS.map(m => ({ id: m.id, object: "model", created: 0, owned_by: "dia" }));
      return sendJson(res, 200, { object: "list", data });
    }

    if (req.method === "POST" && (path === "/v1/chat/completions" || path === "/chat/completions")) {
      const body = JSON.parse((await readBody(req)).toString());
      const model = normalizeModel(body.model);
      const { system, messages } = openaiToAnthropic(body.messages || []);
      const st = sanitizeTools(openaiToolsToAnthropic(body.tools), body.tool_choice);
      const acc = pickAccount();
      const payload = defaultPayload(model, ensureEndsWithUser(repairToolPairs(messages)), {
        system,
        tools: st.tools,
        tool_choice: st.tool_choice,
        temperature: clampTemperature(body.temperature),
        max_tokens: body.max_tokens,
        stop_sequences: body.stop,
      }, acc);
      const { r: up, key, ctx } = await callDia(payload, acc);
      const cmplId = "chatcmpl-" + crypto.randomBytes(8).toString("hex");
      const created = Math.floor(Date.now() / 1000);

      if (!body.stream) {
        let text = "", finish = "stop";
        for await (const ev of iterateEvents(up.body, key, ctx)) {
          try {
            const d = JSON.parse(ev.json);
            if (ev.event === "content_block_delta" && d.delta?.type === "text_delta") text += d.delta.text || "";
            if (ev.event === "message_delta" && d.delta?.stop_reason) finish = d.delta.stop_reason === "tool_use" ? "tool_calls" : "stop";
          } catch {}
        }
        return sendJson(res, 200, {
          id: cmplId, object: "chat.completion", created, model,
          choices: [{ index: 0, message: { role: "assistant", content: text }, finish_reason: finish }],
        });
      }

      res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8", "cache-control": "no-cache", "connection": "keep-alive" });
      const sendChunk = (obj) => res.write("data: " + JSON.stringify(obj) + "\n\n");
      sendChunk({ id: cmplId, object: "chat.completion.chunk", created, model, choices: [{ index: 0, delta: { role: "assistant" }, finish_reason: null }] });
      let finished = false;
      for await (const ev of iterateEvents(up.body, key, ctx)) {
        let d; try { d = JSON.parse(ev.json); } catch { continue; }
        if (ev.event === "content_block_delta" && d.delta?.type === "text_delta") {
          if (d.delta.text) sendChunk({ id: cmplId, object: "chat.completion.chunk", created, model, choices: [{ index: 0, delta: { content: d.delta.text }, finish_reason: null }] });
        } else if (ev.event === "message_delta" && d.delta?.stop_reason) {
          const fr = d.delta.stop_reason === "tool_use" ? "tool_calls" : "stop";
          sendChunk({ id: cmplId, object: "chat.completion.chunk", created, model, choices: [{ index: 0, delta: {}, finish_reason: fr }] });
          finished = true;
        }
      }
      if (!finished) sendChunk({ id: cmplId, object: "chat.completion.chunk", created, model, choices: [{ index: 0, delta: {}, finish_reason: "stop" }] });
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }

    if (req.method === "POST" && (path === "/v1/messages" || path === "/messages")) {
      const body = JSON.parse((await readBody(req)).toString());
      const model = normalizeModel(body.model);
      const acc = pickAccount();
      const st2 = sanitizeTools(body.tools, body.tool_choice);
      // 把客户端发来的 Anthropic 请求补上 Dia 需要的字段
      const payload = {
        model, max_tokens: Number(body.max_tokens) > 0 ? Number(body.max_tokens) : 32000,
        stream: true,
        messages: ensureEndsWithUser(repairToolPairs(body.messages || [])),
        system: body.system,
        tools: st2.tools,
        tool_choice: st2.tool_choice,
        temperature: clampTemperature(body.temperature),
        stop_sequences: body.stop_sequences,
        thinking: body.thinking || { type: "adaptive", display: "summarized" },
        output_config: body.output_config || { effort: "medium" },
        metadata: body.metadata || { user_id: JSON.stringify({ device_id: ((acc || STATE()) && (acc || STATE()).telemetryId) || "", account_uuid: "", session_id: crypto.randomUUID() }) },
        anthropic_version: "vertex-2023-10-16",
        feature: "clia", sub_feature: "chat", qos: "user_blocking",
      };
      for (const k of Object.keys(payload)) if (payload[k] === undefined) delete payload[k];
      const { r: up, key, ctx } = await callDia(payload, acc);

      if (body.stream === false) {
        // 聚合为 Anthropic message 对象
        const blocks = new Map();
        let message = { id: "msg_" + crypto.randomBytes(8).toString("hex"), type: "message", role: "assistant", model, content: [], stop_reason: "end_turn", stop_sequence: null, usage: { input_tokens: 0, output_tokens: 0 } };
        for await (const ev of iterateEvents(up.body, key, ctx)) {
          let d; try { d = JSON.parse(ev.json); } catch { continue; }
          if (ev.event === "message_start" && d.message) {
            message.id = d.message.id || message.id;
            if (d.message.usage) message.usage = { ...message.usage, ...d.message.usage };
          } else if (ev.event === "content_block_start" && d.content_block) {
            blocks.set(d.index, { ...d.content_block });
          } else if (ev.event === "content_block_delta" && d.delta) {
            const b = blocks.get(d.index); if (!b) continue;
            const dl = d.delta;
            if (dl.type === "text_delta") b.text = (b.text || "") + (dl.text || "");
            else if (dl.type === "thinking_delta") b.thinking = (b.thinking || "") + (dl.thinking || "");
            else if (dl.type === "signature_delta") b.signature = (b.signature || "") + (dl.signature || "");
            else if (dl.type === "input_json_delta") b.__json = (b.__json || "") + (dl.partial_json || "");
          } else if (ev.event === "content_block_stop") {
            const b = blocks.get(d.index);
            if (b && b.type === "tool_use") { try { b.input = b.__json ? JSON.parse(b.__json) : (b.input || {}); } catch {} delete b.__json; }
          } else if (ev.event === "message_delta") {
            if (d.delta?.stop_reason) message.stop_reason = d.delta.stop_reason;
            if (d.usage) message.usage = { ...message.usage, ...d.usage };
          }
        }
        message.content = [...blocks.entries()].sort((a, b) => a[0] - b[0]).map(([, b]) => b);
        return sendJson(res, 200, message);
      }

      res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8", "cache-control": "no-cache", "connection": "keep-alive" });
      for await (const ev of iterateEvents(up.body, key, ctx)) {
        if (ev.event === "safety_check_result" || ev.event === "session_metadata") continue;
        res.write(`event: ${ev.event}\ndata: ${ev.json}\n\n`);
      }
      res.end();
      return;
    }

    return sendJson(res, 404, { error: { message: "not found: " + path } });
  } catch (e) {
    console.error("[dia-proxy] error:", e && e.stack || e);
    try {
      if (!res.headersSent) sendJson(res, 502, { error: { message: String(e && e.message || e), type: "upstream_error" } });
      else res.end();
    } catch {}
  }
});

server.listen(PORT, BIND_HOST, () => {
  console.log(`[dia-proxy] listening on ${BIND_HOST}:${PORT}  proxy=${PROXY_URL || "(direct)"}  state=${STATE_PATH}`);
});
