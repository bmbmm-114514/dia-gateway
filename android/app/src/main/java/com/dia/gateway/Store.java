package com.dia.gateway;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 账号存储：SharedPreferences（应用私有目录，JSON 字符串）。
 * 账号字段与 linux 版 dia-proxy 的 accounts.json 一致：
 *   uuid, sk_hex, pk_hex, token, refreshToken, userID, email, telemetryId
 */
public final class Store {
    private static final String PREF = "dia-accounts";
    private static final String K = "data";

    public static final class Account {
        public String uuid = "";
        public String skHex = "";
        public String pkHex = "";
        public String token = "";
        public String refreshToken = "";
        public String userID = "";
        public String email = "";
        public String telemetryId = "";
        public String addedAt = "";

        public Device device() { return new Device(uuid, skHex, pkHex); }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("uuid", uuid);
                o.put("sk_hex", skHex);
                o.put("pk_hex", pkHex);
                o.put("token", token);
                o.put("refreshToken", refreshToken);
                o.put("userID", userID);
                o.put("email", email);
                o.put("telemetryId", telemetryId);
                o.put("addedAt", addedAt);
            } catch (Exception ignored) {}
            return o;
        }

        public static Account fromJson(JSONObject o) {
            Account a = new Account();
            a.uuid = o.optString("uuid", o.optString("deviceId", ""));
            a.skHex = o.optString("sk_hex", "");
            a.pkHex = o.optString("pk_hex", "");
            a.token = o.optString("token", o.optString("accessToken", ""));
            a.refreshToken = o.optString("refreshToken", o.optString("refresh_token", ""));
            a.userID = o.optString("userID", o.optString("userId", ""));
            a.email = o.optString("email", "");
            a.telemetryId = o.optString("telemetryId", "");
            a.addedAt = o.optString("addedAt", "");
            if (a.telemetryId.isEmpty()) a.telemetryId = randomHex(32);
            if (a.email.isEmpty()) a.email = emailFromToken(a.token);
            return a;
        }

        public boolean valid() {
            return !uuid.isEmpty() && !skHex.isEmpty() && !pkHex.isEmpty()
                    && (!token.isEmpty() || !refreshToken.isEmpty());
        }

        public boolean hasRefresh() { return !refreshToken.isEmpty(); }
    }

    private final SharedPreferences sp;
    private final List<Account> accounts = new ArrayList<>();
    private int current = 0;
    private boolean poll = false;

    public Store(Context ctx) {
        sp = ctx == null ? null : ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        load();
    }

    private void load() {
        accounts.clear();
        if (sp == null) return;
        String raw = sp.getString(K, "");
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONObject j = new JSONObject(raw);
            current = j.optInt("current", 0);
            poll = j.optBoolean("poll", false);
            JSONArray arr = j.optJSONArray("accounts");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) {
                        Account a = Account.fromJson(o);
                        if (a.valid()) accounts.add(a);
                    }
                }
            }
        } catch (Exception e) {
            Lg.w("加载账号失败: " + e.getMessage());
        }
        if (current < 0 || current >= accounts.size()) current = accounts.isEmpty() ? 0 : accounts.size() - 1;
    }

    public synchronized void save() {
        if (sp == null) return;
        try {
            JSONObject j = new JSONObject();
            j.put("current", current);
            j.put("poll", poll);
            JSONArray arr = new JSONArray();
            for (Account a : accounts) arr.put(a.toJson());
            j.put("accounts", arr);
            sp.edit().putString(K, j.toString()).apply();
        } catch (Exception e) {
            Lg.w("保存账号失败: " + e.getMessage());
        }
    }

    public synchronized List<Account> accounts() { return new ArrayList<>(accounts); }
    public synchronized int currentIndex() { return current; }
    public synchronized Account current() {
        if (accounts.isEmpty()) return null;
        if (current < 0 || current >= accounts.size()) current = 0;
        return accounts.get(current);
    }
    public synchronized void setCurrent(int i) {
        if (i >= 0 && i < accounts.size()) { current = i; save(); }
    }
    /** 账号轮询开关：开启后请求按顺序轮流使用所有账号。 */
    public synchronized boolean isPoll() { return poll; }
    public synchronized void setPoll(boolean v) { poll = v; save(); }
    public synchronized void add(Account a) {
        if (a.telemetryId.isEmpty()) a.telemetryId = randomHex(32);
        if (a.addedAt.isEmpty()) a.addedAt = Long.toString(System.currentTimeMillis());
        accounts.add(a);
        current = accounts.size() - 1;
        save();
    }
    public synchronized void remove(int i) {
        if (i >= 0 && i < accounts.size()) {
            accounts.remove(i);
            if (current >= accounts.size()) current = Math.max(0, accounts.size() - 1);
            save();
        }
    }
    public synchronized void update(Account a) { save(); }

    /** 从 JSON 文本导入账号（支持导出格式 {current,poll,accounts:[...]}、{accounts:[...]}、数组或单个账号对象）。
     *  返回新增数量；重复 uuid 跳过。 */
    public synchronized int importJson(String text) {
        if (text == null) throw new IllegalArgumentException("JSON 为空");
        String t = text.trim();
        if (t.startsWith("\uFEFF")) t = t.substring(1).trim();
        JSONObject root;
        try { root = new JSONObject(t); }
        catch (Exception e) {
            try {
                // 也可能是数组
                JSONArray arr = new JSONArray(t);
                return addFromArray(arr, null);
            } catch (Exception e2) {
                throw new IllegalArgumentException("不是合法 JSON：" + e.getMessage());
            }
        }
        if (root.has("accounts") && root.optJSONArray("accounts") != null) {
            int added = addFromArray(root.optJSONArray("accounts"), root);
            return added;
        }
        // 单个账号对象
        JSONArray one = new JSONArray();
        one.put(root);
        return addFromArray(one, null);
    }

    private int addFromArray(JSONArray arr, JSONObject root) {
        int added = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Account a = Account.fromJson(o);
            if (!a.valid()) continue;
            boolean dup = false;
            for (Account ex : accounts) {
                if (ex.uuid.equalsIgnoreCase(a.uuid)) { dup = true; break; }
            }
            if (dup) continue;
            if (a.telemetryId.isEmpty()) a.telemetryId = randomHex(32);
            if (a.addedAt.isEmpty()) a.addedAt = Long.toString(System.currentTimeMillis());
            accounts.add(a);
            added++;
        }
        if (added > 0) {
            if (root != null) {
                if (root.has("poll")) poll = root.optBoolean("poll", poll);
                int cur = root.optInt("current", -1);
                if (cur >= 0 && cur < accounts.size()) current = cur;
                else current = accounts.size() - 1;
            } else {
                current = accounts.size() - 1;
            }
            save();
        }
        return added;
    }

    // ---------- JWT 小工具 ----------
    public static JSONObject jwtPayload(String token) {
        try {
            String[] parts = String.valueOf(token).split("\\.");
            if (parts.length < 2) return new JSONObject();
            byte[] b = android.util.Base64.decode(parts[1], android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
            return new JSONObject(new String(b, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) { return new JSONObject(); }
    }
    public static String emailFromToken(String token) {
        return jwtPayload(token).optString("email", "");
    }
    public static long expFromToken(String token) {
        long exp = jwtPayload(token).optLong("exp", 0);
        return exp * 1000L;
    }
    public static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }
    public static String randomUuidUpper() {
        return UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    }
}
