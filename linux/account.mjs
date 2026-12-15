// 多账号管理：/data/accounts.json 存成 { current, accounts: [...] }
import fs from "node:fs";

export function loadAccounts(path) {
  try {
    const j = JSON.parse(fs.readFileSync(path, "utf8"));
    if (Array.isArray(j)) return { current: 0, accounts: j };
    if (j && Array.isArray(j.accounts)) return { ...j, current: Number(j.current) || 0, accounts: j.accounts, poll: !!j.poll };
    if (j && typeof j === "object" && j.uuid) return { current: 0, accounts: [j], poll: false };
    return { current: 0, accounts: [], poll: false };
  } catch { return { current: 0, accounts: [], poll: false }; }
}
export function saveAccounts(path, obj) {
  try { fs.writeFileSync(path, JSON.stringify(obj, null, 1)); } catch (e) { console.error("save accounts:", e.message); }
}

export function emailFromToken(tok) {
  try {
    const j = JSON.parse(Buffer.from(String(tok).split(".")[1], "base64url").toString());
    return j.email || "";
  } catch { return ""; }
}
export function expFromToken(tok) {
  try {
    const j = JSON.parse(Buffer.from(String(tok).split(".")[1], "base64url").toString());
    return (j.exp || 0) * 1000;
  } catch { return 0; }
}

/** 从浏览器回调地址里挖出 code/state */
export function parseCallback(raw, fallbackState = "") {
  const text = String(raw || "").trim();
  if (!text) return { code: "", state: fallbackState };
  if (text.includes("://") || text.includes("code=")) {
    try {
      const url = text.includes("://") ? new URL(text) : new URL("https://callback.invalid/?" + text.replace(/^\?/, ""));
      const code = url.searchParams.get("code") || "";
      const state = url.searchParams.get("state") || fallbackState;
      if (code) return { code: code.trim(), state: state.trim() };
    } catch {}
  }
  return { code: text, state: fallbackState };
}

/** 从 signin/method 返回的 redirectUrl 里挖出 state（嵌在 continue 的 query 里） */
export function stateFromRedirect(redirectUrl) {
  try {
    const outer = new URL(redirectUrl);
    const direct = outer.searchParams.get("state");
    if (direct) return direct;
    const cont = outer.searchParams.get("continue") || "";
    if (!cont) return "";
    return new URL(cont).searchParams.get("state") || "";
  } catch { return ""; }
}
