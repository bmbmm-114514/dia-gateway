package com.dia.gateway;

import android.content.Context;
import android.content.SharedPreferences;

/** 简单设置。 */
public final class Prefs {

    private static final String P = "dia-prefs";
    private static final String K_PORT = "port";
    private static final String K_PROXY = "proxy";
    private static final String K_API_KEY = "api_key";
    private static final String K_SHOW_USAGE = "show_usage";

    public static int port(Context ctx) {
        return ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
                .getInt(K_PORT, Gateway.DEFAULT_PORT);
    }

    public static void setPort(Context ctx, int port) {
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
                .putInt(K_PORT, port).apply();
    }

    /** 上游代理，空 = 直连。 */
    public static String proxy(Context ctx) {
        return RawHttp.normalizeProxy(ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
                .getString(K_PROXY, Gateway.DEFAULT_PROXY));
    }

    public static void setProxy(Context ctx, String proxy) {
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
                .putString(K_PROXY, RawHttp.normalizeProxy(proxy)).apply();
    }

    /** 本地网关的 API key（客户端要带的 Bearer），空 = 不校验。 */
    public static String apiKey(Context ctx) {
        return ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
                .getString(K_API_KEY, "");
    }

    public static void setApiKey(Context ctx, String key) {
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
                .putString(K_API_KEY, key == null ? "" : key.trim()).apply();
    }
}
