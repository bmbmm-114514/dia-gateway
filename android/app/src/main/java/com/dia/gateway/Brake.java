package com.dia.gateway;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * 上游反滥用风控闸（仿 magpie-dia 的 brake）：
 * 收到 470 / 429 counterabuse 或 403 Cloudflare 后，一段时间内不再向上游发请求，
 * 避免客户端/后台自动重试把风控冷却越撞越长（表现就是「被 470 后连登录也 470、加不了账号」）。
 *
 * 冷却时长：
 *   470/429 counterabuse      10 分钟（连续再中翻倍到 20 分钟）
 *   suspicious_activity       60 分钟
 *   403 Cloudflare            3 分钟
 */
public final class Brake {

    private static final String PREF = "dia-brake";
    private static final long COOLDOWN_COUNTERABUSE = 10 * 60_000L;
    private static final long COOLDOWN_BANNED = 60 * 60_000L;
    private static final long COOLDOWN_BLOCKED = 3 * 60_000L;

    private static SharedPreferences sp;
    private static long until = 0;
    private static String kind = "";
    private static int hits = 0;

    private Brake() {}

    public static synchronized void init(Context ctx) {
        if (ctx == null) return;
        if (sp == null) {
            try {
                sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
                if (until == 0) {
                    until = sp.getLong("until", 0);
                    kind = sp.getString("kind", "");
                    hits = sp.getInt("hits", 0);
                }
            } catch (Exception ignored) {}
        }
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

    /** 被上游拒绝后记账。返回本次冷却毫秒数。 */
    public static synchronized long trip(String text, int status) {
        long now = System.currentTimeMillis();
        if (until != 0 && now >= until) { hits = 0; kind = ""; }
        hits++;
        String low = text == null ? "" : text.toLowerCase(Locale.ROOT);
        String k;
        long base;
        if (status == 403 && isCloudflareText(low)) {
            k = "blocked"; base = COOLDOWN_BLOCKED;
        } else if (low.contains("suspicious_activity")) {
            k = "banned"; base = COOLDOWN_BANNED;
        } else {
            k = "counterabuse"; base = COOLDOWN_COUNTERABUSE;
        }
        long factor = hits >= 2 ? 2 : 1;
        until = now + base * factor;
        kind = k;
        persist();
        Lg.w("上游风控（" + k + "）：暂停请求 " + ((until - now) / 1000) + " 秒");
        return until - now;
    }

    public static synchronized long remainingMs() {
        long now = System.currentTimeMillis();
        if (until == 0) return 0;
        if (now < until) return until - now;
        until = 0; kind = ""; hits = 0;
        persist();
        return 0;
    }

    public static synchronized boolean isBlocked() { return remainingMs() > 0; }

    public static synchronized String kind() { return kind; }

    /** 冷却中返回给用户看的提示；未冷却返回 null。 */
    public static synchronized String blockMessage() {
        long ms = remainingMs();
        if (ms <= 0) return null;
        long sec = (ms + 999) / 1000;
        String t = sec >= 60 ? ((sec + 59) / 60) + " 分钟" : sec + " 秒";
        if ("banned".equals(kind)) {
            return "上游反滥用风控（suspicious_activity）：为免加重风控，已暂停向上游发请求，约 " + t + " 后可再试（期间别反复重试，可换节点/账号）";
        }
        if ("blocked".equals(kind)) {
            return "出口被 Cloudflare 拦截（403）：已暂停请求约 " + t + "，建议换节点后再试";
        }
        return "上游反滥用风控（470 counterabuse）：为免加重风控，已暂停向上游发请求，约 " + t + " 后可再试（不要连续重试，可换节点）";
    }

    /** 用户确认已换节点/网络后手动解除。 */
    public static synchronized void clear() {
        until = 0; kind = ""; hits = 0;
        persist();
        Lg.i("已手动清除风控冷却");
    }

    private static void persist() {
        if (sp == null) return;
        try {
            sp.edit().putLong("until", until).putString("kind", kind).putInt("hits", hits).apply();
        } catch (Exception ignored) {}
    }
}
