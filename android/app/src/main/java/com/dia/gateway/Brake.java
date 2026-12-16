package com.dia.gateway;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.Locale;

/**
 * 上游反滥用风控冷却闸（按账号隔离，仿 magpie-dia 的 brake）：
 *   470/429 + suspicious_activity（账号被标记/封号）→ 只冷却该账号，其他账号照常可用
 *   470/429 + counterabuse（传输层/频率风控）      → 只冷却该账号，其他账号仍可试
 *   403 Cloudflare（出口 IP 被封）                 → 全局短冷却
 *   登录接口（无账号）用独立 key "login"，不连坐已有账号。
 * 冷却期内该 key 不再向上游发请求，避免客户端/后台自动重试把风控越撞越长。
 *
 * 冷却时长：counterabuse 10 分钟（连续再中翻倍 20 分钟）、suspicious_activity 60 分钟、403 3 分钟。
 */
public final class Brake {

    private static final String PREF = "dia-brake";
    private static final String KEY_ENTRIES = "entries";
    private static final String KEY_GLOBAL = "__global__";
    public static final String KEY_LOGIN = "login";

    private static final long COOLDOWN_COUNTERABUSE = 10 * 60_000L;
    private static final long COOLDOWN_BANNED = 60 * 60_000L;
    private static final long COOLDOWN_BLOCKED = 3 * 60_000L;

    private static SharedPreferences sp;
    private static JSONObject entries = new JSONObject();

    private Brake() {}

    public static synchronized void init(Context ctx) {
        if (ctx == null || sp != null) return;
        try {
            sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY_ENTRIES, "");
            if (raw != null && !raw.isEmpty()) {
                JSONObject j = new JSONObject(raw);
                entries = j.optJSONObject("entries") != null ? j.getJSONObject("entries") : j;
            }
        } catch (Exception ignored) {}
    }

    public static boolean isAbuseText(String text) {
        String low = text == null ? "" : text.toLowerCase(Locale.ROOT);
        return low.contains("counterabuse") || low.contains("suspicious_activity");
    }

    public static boolean isCloudflareText(String text) {
        String low = text == null ? "" : text.toLowerCase(Locale.ROOT);
        return low.contains("attention required") || low.contains("just a moment")
                || low.contains("cf-error") || low.contains("cloudflare");
    }

    private static String classify(String text, int status) {
        String low = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (status == 403 && isCloudflareText(low)) return "blocked";
        // 上游 470/429 的 body 是 {"code":"suspicious_activity","message":"request blocked by counterabuse"}：
        // code 字段永远是 suspicious_activity，真正区分两类的是 message：
        //   message 含 counterabuse（频率/传输层判定）→ 短冷却，不是账号被封；
        //   含 account_mining / ai_farming / brute_forcing / bot_identity 等才是账号级封禁。
        if (low.contains("counterabuse")) return "counterabuse";
        if (low.contains("account_mining") || low.contains("ai_farming")
                || low.contains("brute_forcing") || low.contains("bot_identity")) return "banned";
        if (low.contains("suspicious_activity")) return "banned";
        return "counterabuse";
    }

    private static JSONObject activeEntry(String key) {
        JSONObject e = entries.optJSONObject(key);
        if (e == null) return null;
        long until = e.optLong("until", 0);
        if (until <= 0) return null;
        if (System.currentTimeMillis() < until) return e;
        entries.remove(key);
        persist();
        return null;
    }

    public static synchronized long remainingMs(String key) {
        JSONObject e = activeEntry(key);
        return e == null ? 0 : e.optLong("until", 0) - System.currentTimeMillis();
    }

    private static String messageFor(String kind, long ms) {
        long sec = (ms + 999) / 1000;
        String t = sec >= 60 ? ((sec + 59) / 60) + " 分钟" : sec + " 秒";
        if ("banned".equals(kind)) {
            return "该账号被上游反滥用标记（suspicious_activity）：已暂停使用该账号约 " + t + "（其他账号不受影响；可换账号或稍后再试）";
        }
        if ("blocked".equals(kind)) {
            return "出口被 Cloudflare 拦截（403）：已暂停请求约 " + t + "，建议换节点后再试";
        }
        return "该账号刚触发上游反滥用风控（470/429 counterabuse，频率/传输层判定，不是封号）：已暂停使用该账号约 " + t + "（其他账号不受影响；可换账号/节点，别连续重试）";
    }

    /** 检查某 key（账号 uuid 或 "login"）是否在冷却中；全局 403 冷却对所有 key 生效。返回提示或 null。 */
    public static synchronized String check(String key) {
        JSONObject g = activeEntry(KEY_GLOBAL);
        if (g != null) return messageFor(g.optString("kind", "blocked"), g.optLong("until", 0) - System.currentTimeMillis());
        String k = key == null ? KEY_LOGIN : key;
        JSONObject e = activeEntry(k);
        if (e != null) return messageFor(e.optString("kind", "counterabuse"), e.optLong("until", 0) - System.currentTimeMillis());
        return null;
    }

    /** 被上游拒绝后记账（按 key 隔离）。返回本次冷却毫秒数。 */
    public static synchronized long trip(String text, int status, String key) {
        String kind = classify(text, status);
        String k = "blocked".equals(kind) ? KEY_GLOBAL : (key == null ? KEY_LOGIN : key);
        long now = System.currentTimeMillis();
        JSONObject prev = entries.optJSONObject(k);
        int hits = 1;
        if (prev != null && prev.optLong("until", 0) > now) hits = prev.optInt("hits", 0) + 1;
        long base = "banned".equals(kind) ? COOLDOWN_BANNED : ("blocked".equals(kind) ? COOLDOWN_BLOCKED : COOLDOWN_COUNTERABUSE);
        long factor = hits >= 2 ? 2 : 1;
        long until = now + base * factor;
        try {
            JSONObject e = new JSONObject();
            e.put("until", until);
            e.put("kind", kind);
            e.put("hits", hits);
            entries.put(k, e);
        } catch (Exception ignored) {}
        persist();
        Lg.w("上游风控（" + kind + "，账号 " + (KEY_LOGIN.equals(k) ? "登录接口" : k.substring(0, Math.min(8, k.length()))) + "）：暂停该账号 " + ((until - now) / 1000) + " 秒");
        return until - now;
    }

    /** 某账号是否在冷却中（给轮询跳过用）。 */
    public static synchronized boolean accountCooling(String uuid) {
        if (uuid == null) return false;
        if (activeEntry(KEY_GLOBAL) != null) return true;
        return activeEntry(uuid) != null;
    }

    public static synchronized boolean isLoginBlocked() { return check(KEY_LOGIN) != null; }

    public static synchronized boolean anyBlocked() {
        JSONObject g = activeEntry(KEY_GLOBAL);
        if (g != null) return true;
        for (Iterator<String> it = entries.keys(); it.hasNext(); ) {
            String k = it.next();
            if (activeEntry(k) != null) return true;
        }
        return false;
    }

    /** 某 key 冷却中的提示；未冷却返回 null。 */
    public static synchronized String blockMessage(String key) { return check(key); }

    /** 成功一次就清掉该账号的冷却。 */
    public static synchronized void reset(String key) {
        if (key == null) return;
        if (entries.has(key)) { entries.remove(key); persist(); }
    }

    /** 用户确认已换节点/网络后手动全部解除。 */
    public static synchronized void clear() {
        entries = new JSONObject();
        persist();
        Lg.i("已手动清除风控冷却");
    }

    private static void persist() {
        if (sp == null) return;
        try {
            JSONObject root = new JSONObject();
            root.put("entries", entries);
            sp.edit().putString(KEY_ENTRIES, root.toString()).apply();
        } catch (Exception ignored) {}
    }
}
