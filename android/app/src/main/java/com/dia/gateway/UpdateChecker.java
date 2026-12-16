package com.dia.gateway;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/** 自动检查更新：查询 GitHub Releases 最新版本，与当前 BuildConfig.VERSION_NAME 比较。 */
public final class UpdateChecker {
    public static final String REPO = "bmbmm-114514/dia-gateway";

    public static final class Info {
        public boolean ok;
        public String current = BuildConfig.VERSION_NAME;
        public String latest = "";
        public boolean hasUpdate;
        public String url = "";
        public String notes = "";
        public String error = "";
    }

    private UpdateChecker() {}

    public static String currentVersion() { return BuildConfig.VERSION_NAME; }

    private static int cmpVer(String a, String b) {
        String[] pa = a.replaceFirst("^[vV]", "").split("[.\\-]");
        String[] pb = b.replaceFirst("^[vV]", "").split("[.\\-]");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = 0, y = 0;
            try { if (i < pa.length) x = Integer.parseInt(pa[i].replaceAll("[^0-9].*$", "")); } catch (Exception ignored) {}
            try { if (i < pb.length) y = Integer.parseInt(pb[i].replaceAll("[^0-9].*$", "")); } catch (Exception ignored) {}
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    /** 同步查询（别在主线程调用）。 */
    public static Info check() {
        Info out = new Info();
        HttpURLConnection c = null;
        try {
            URL u = new URL("https://api.github.com/repos/" + REPO + "/releases/latest");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "dia-gateway/" + currentVersion());
            c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("github HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            out.latest = j.optString("tag_name", "").replaceFirst("^[vV]", "");
            out.url = j.optString("html_url", "https://github.com/" + REPO + "/releases/latest");
            String body = j.optString("body", "");
            out.notes = body.length() > 600 ? body.substring(0, 600) : body;
            out.hasUpdate = cmpVer(out.latest, out.current) > 0;
            out.ok = true;
        } catch (Exception e) {
            out.error = String.valueOf(e.getMessage());
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
        return out;
    }

    public static Info cached(Context ctx) {
        Info out = new Info();
        if (ctx == null) return out;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences("dia-update", Context.MODE_PRIVATE);
            out.latest = sp.getString("latest", "");
            out.url = sp.getString("url", "");
            out.notes = sp.getString("notes", "");
            out.error = sp.getString("error", "");
            out.ok = sp.getBoolean("ok", false);
            out.hasUpdate = cmpVer(out.latest, out.current) > 0;
        } catch (Exception ignored) {}
        return out;
    }

    public static void save(Context ctx, Info info) {
        if (ctx == null || info == null) return;
        try {
            ctx.getApplicationContext().getSharedPreferences("dia-update", Context.MODE_PRIVATE).edit()
                    .putString("latest", info.latest)
                    .putString("url", info.url)
                    .putString("notes", info.notes)
                    .putString("error", info.error)
                    .putBoolean("ok", info.ok)
                    .putLong("at", System.currentTimeMillis())
                    .apply();
        } catch (Exception ignored) {}
    }
}
