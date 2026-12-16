package com.dia.gateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.KeyAgreement;

/**
 * Dia 协议客户端：账号域 + key-exchange + /claude/messages（Watchtower 加解密）。
 */
public final class DiaClient {

    public static final String ACCOUNT_HOST = "account.diabrowser.engineering";
    public static final String AI_HOST = "ai-service.diabrowser.engineering";
    public static final String CHAT_PATH = "/claude/messages";
    public static final String KEY_PATH = "/key-exchange";

    public static final String CLIENT_VERSION = "Dia Windows 1.10.1 (2)";
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36";
    public static final String ANTHROPIC_VERSION = "2023-06-01";
    public static final String ANTHROPIC_BETA = "claude-code-20250219,interleaved-thinking-2025-05-14,web-search-2025-03-05,thinking-token-count-2026-05-13,tool-search-tool-2025-10-19,effort-2025-11-24";

    public static final String[] MODEL_IDS = {
            "claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-6",
            "claude-sonnet-5-5", "claude-sonnet-5", "claude-haiku-5-5"
    };
    public static final int[] MODEL_OUTPUT = {32000, 32000, 32000, 32000, 16384, 16384, 8192};

    // 长思考模型（opus）一次响应可能要好几分钟，读超时给足 10 分钟
    private static final int TIMEOUT = 600000;

    public static final class DiaException extends Exception {
        public final int status;
        public DiaException(String msg) { super(msg); this.status = 0; }
        public DiaException(String msg, int status) { super(msg); this.status = status; }
    }

    private final Store store;
    private final String proxy;
    private final Map<String, String> cookies = new HashMap<>(); // host -> "name=value; ..."
    private final Map<String, SessionKey> sessions = new HashMap<>();
    private final Object refreshLock = new Object();

    private static final class SessionKey {
        byte[] key;
        String kms;
        long at;
    }

    public DiaClient(Store store, String proxy) {
        this.store = store;
        this.proxy = proxy;
    }

    private void checkBrake(String key) throws Exception {
        String msg = Brake.blockMessage(key);
        if (msg != null) throw new DiaException(msg, 470);
    }

    private void noteResponse(RawHttp.Response r, String bodyText, String key) {
        if (r.status == 470 || r.status == 429 || (r.status == 403 && Brake.isCloudflareText(bodyText))) {
            Brake.trip(bodyText, r.status, key);
        }
    }

    public String proxy() { return proxy; }

    // ---------------- cookie jar ----------------
    private synchronized void storeCookies(String host, RawHttp.Response r) {
        if (r.setCookie == null || r.setCookie.isEmpty()) return;
        Map<String, String> kv = new LinkedHashMap<>();
        String cur = cookies.get(host);
        if (cur != null) {
            for (String part : cur.split("; ")) {
                int i = part.indexOf('=');
                if (i > 0) kv.put(part.substring(0, i), part.substring(i + 1));
            }
        }
        for (String sc : r.setCookie) {
            String first = sc.split(";")[0].trim();
            int i = first.indexOf('=');
            if (i > 0) kv.put(first.substring(0, i), first.substring(i + 1));
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : kv.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        cookies.put(host, sb.toString());
    }

    private synchronized String cookieHeader(String host) {
        return cookies.get(host);
    }

    private void ensureCf(String host, String auth, String deviceHeader) throws Exception {
        if (cookieHeader(host) != null) return;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA);
        h.put("Accept", "*/*");
        if (auth != null) h.put("Authorization", auth);
        if (deviceHeader != null) h.put("X-Dia-Device-Id", deviceHeader);
        RawHttp.Response r = RawHttp.request(proxy, host, "GET", "/health", h, null, 30000);
        storeCookies(host, r);
    }

    private Map<String, String> baseHeaders(String token, Device dev) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA);
        h.put("X-Client-Version", CLIENT_VERSION);
        h.put("Sec-Fetch-Site", "none");
        h.put("Sec-Fetch-Mode", "no-cors");
        h.put("Sec-Fetch-Dest", "empty");
        h.put("Priority", "u=4, i");
        if (dev != null) h.put("X-Dia-Device-Id", dev.signedHeader());
        if (token != null && !token.isEmpty()) h.put("Authorization", "Bearer " + token);
        return h;
    }

    private RawHttp.Response accountCall(String method, String path, String token, Device dev, JSONObject body) throws Exception {
        Map<String, String> h = baseHeaders(token, dev);
        h.put("Content-Type", "application/json");
        byte[] b = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        RawHttp.Response r = RawHttp.request(proxy, ACCOUNT_HOST, method, path, h, b, TIMEOUT);
        storeCookies(ACCOUNT_HOST, r);
        return r;
    }

    // ---------------- token refresh ----------------
    public String ensureToken(Store.Account acc) throws Exception {
        if (acc == null) throw new DiaException("还没有账号");
        long exp = Store.expFromToken(acc.token);
        if (acc.token == null || acc.token.isEmpty() || System.currentTimeMillis() > exp - 5 * 60 * 1000L) {
            refresh(acc);
        }
        return acc.token;
    }

    public void refresh(Store.Account acc) throws Exception {
        synchronized (refreshLock) {
            checkBrake(acc.uuid);
            if (acc.refreshToken == null || acc.refreshToken.isEmpty()) throw new DiaException("没有 refreshToken，无法续期", 401);
            Device dev = acc.device();
            String blob = dev.signedBlob();
            ensureCf(ACCOUNT_HOST, "Bearer " + acc.token, acc.uuid + ":" + blob);
            JSONObject body = new JSONObject();
            body.put("refreshToken", acc.refreshToken);
            body.put("deviceId", acc.uuid);
            body.put("deviceSignature", blob);
            Map<String, String> h = baseHeaders(acc.token, dev);
            h.put("Content-Type", "application/json");
            String ck = cookieHeader(ACCOUNT_HOST);
            if (ck != null) h.put("Cookie", ck);
            RawHttp.Response r = RawHttp.request(proxy, ACCOUNT_HOST, "POST", "/signin/refreshToken",
                    h, body.toString().getBytes(StandardCharsets.UTF_8), TIMEOUT);
            storeCookies(ACCOUNT_HOST, r);
            if (r.status != 200) {
                String rt = r.text();
                noteResponse(r, rt, acc.uuid);
                throw new DiaException("refreshToken HTTP " + r.status + ": " + trim(rt, 200), r.status);
            }
            JSONObject j = new JSONObject(r.text());
            JSONObject res = j.optJSONObject("result") != null ? j.getJSONObject("result") : j;
            String tok = res.optString("token", "");
            if (tok.isEmpty()) throw new DiaException("refreshToken 响应里没有 token");
            acc.token = tok;
            if (res.has("refreshToken")) acc.refreshToken = res.optString("refreshToken", acc.refreshToken);
            if (res.has("userID")) acc.userID = res.optString("userID", acc.userID);
            if (acc.email == null || acc.email.isEmpty()) acc.email = Store.emailFromToken(tok);
            if (store != null) store.update(acc);
            sessions.remove(acc.uuid);
            Brake.reset(acc.uuid);
            Lg.i("token 已续期 " + (acc.email.isEmpty() ? acc.uuid : acc.email));
        }
    }

    // ---------------- key exchange ----------------
    public static byte[] uncompressedPoint(KeyPair kp) {
        java.security.interfaces.ECPublicKey pk = (java.security.interfaces.ECPublicKey) kp.getPublic();
        ECPoint w = pk.getW();
        byte[] out = new byte[65];
        out[0] = 0x04;
        putFixed(w.getAffineX(), out, 1, 32);
        putFixed(w.getAffineY(), out, 33, 32);
        return out;
    }

    private static void putFixed(BigInteger n, byte[] out, int off, int len) {
        byte[] b = n.toByteArray();
        int copy = Math.min(b.length, len);
        int srcOff = b.length - copy;
        System.arraycopy(b, srcOff, out, off + (len - copy), copy);
    }

    private static ECParameterSpec p256() throws Exception {
        AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
        ap.init(new ECGenParameterSpec("secp256r1"));
        return ap.getParameterSpec(ECParameterSpec.class);
    }

    private static PublicKey decodeServerKey(byte[] sp) throws Exception {
        if (sp.length == 64) {
            byte[] t = new byte[65];
            t[0] = 0x04;
            System.arraycopy(sp, 0, t, 1, 64);
            sp = t;
        }
        if (sp.length != 65 || sp[0] != 0x04) throw new Exception("bad server ephemeral key length " + sp.length);
        BigInteger x = new BigInteger(1, java.util.Arrays.copyOfRange(sp, 1, 33));
        BigInteger y = new BigInteger(1, java.util.Arrays.copyOfRange(sp, 33, 65));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), p256()));
    }

    private SessionKey ensureSessionKey(Store.Account acc) throws Exception {
        checkBrake(acc.uuid);
        String tok = ensureToken(acc);
        SessionKey cached = sessions.get(acc.uuid);
        if (cached != null && System.currentTimeMillis() - cached.at < 20 * 60 * 1000L && cached.kms != null) return cached;

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        byte[] pub65 = uncompressedPoint(kp);
        String pubB64 = Base64.getEncoder().encodeToString(pub65);

        Device dev = acc.device();
        ensureCf(AI_HOST, "Bearer " + tok, dev.signedHeader());
        Map<String, String> h = baseHeaders(tok, dev);
        h.put("Content-Type", "application/json");
        String ck = cookieHeader(AI_HOST);
        if (ck != null) h.put("Cookie", ck);
        JSONObject body = new JSONObject();
        body.put("clientPublicKey", pubB64);
        RawHttp.Response r = RawHttp.request(proxy, AI_HOST, "POST", KEY_PATH, h,
                body.toString().getBytes(StandardCharsets.UTF_8), TIMEOUT);
        storeCookies(AI_HOST, r);
        if (r.status != 200) {
            String kt = r.text();
            noteResponse(r, kt, acc.uuid);
            throw new DiaException("key-exchange HTTP " + r.status + ": " + trim(kt, 200), r.status);
        }
        JSONObject kx = new JSONObject(r.text());
        byte[] sp = Base64.getDecoder().decode(kx.optString("serverEphemeralPublicKey", ""));
        PublicKey serverPub = decodeServerKey(sp);
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(kp.getPrivate());
        ka.doPhase(serverPub, true);
        byte[] shared = ka.generateSecret();
        byte[] key = MessageDigest.getInstance("SHA-256").digest(shared);
        SessionKey s = new SessionKey();
        s.key = key;
        s.kms = kx.optString("encryptedSharedSecret", "");
        s.at = System.currentTimeMillis();
        sessions.put(acc.uuid, s);
        return s;
    }

    // ---------------- chat ----------------
    public static final class ChatResult {
        public byte[] key;
        public byte[] ctx;
        public RawHttp.Response response;
    }

    public ChatResult openChat(Store.Account acc, JSONObject payload) throws Exception {
        checkBrake(acc.uuid);
        String tok = ensureToken(acc);
        SessionKey s = ensureSessionKey(acc);
        byte[] ctx = Watchtower.randomCtx();
        byte[] wire = Watchtower.sealBody(payload.toString().getBytes(StandardCharsets.UTF_8), s.key, ctx, CHAT_PATH);

        Device dev = acc.device();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/octet-stream");
        h.put("Authorization", "Bearer " + tok);
        h.put("User-Agent", UA);
        h.put("X-Client-Version", CLIENT_VERSION);
        h.put("Anthropic-Version", ANTHROPIC_VERSION);
        h.put("Anthropic-Beta", ANTHROPIC_BETA);
        h.put("x-bcny-message-id", Store.randomUuidUpper());
        h.put("x-bcny-session-id", Store.randomUuidUpper());
        h.put("x-bcny-dlp-resource-reporting", "1");
        h.put("x-bcny-dlp-resource-reporting-version", "2");
        h.put("x-bcny-encryption-context", Watchtower.contextHeader(ctx));
        h.put("x-server-data-encrypted", s.kms);
        h.put("X-Dia-Device-Id", dev.signedHeader());
        h.put("sec-fetch-site", "none");
        h.put("sec-fetch-mode", "no-cors");
        h.put("sec-fetch-dest", "empty");
        h.put("priority", "u=4, i");
        h.put("Accept", "*/*");
        String tr = Store.randomHex(16);
        h.put("traceparent", "00-" + tr + "-" + tr.substring(0, 16) + "-01");
        String ck = cookieHeader(AI_HOST);
        if (ck != null) h.put("Cookie", ck);

        RawHttp.Response r = RawHttp.request(proxy, AI_HOST, "POST", CHAT_PATH, h, wire, TIMEOUT);
        storeCookies(AI_HOST, r);
        ChatResult out = new ChatResult();
        out.key = s.key;
        out.ctx = ctx;
        out.response = r;
        if (r.status != 200) {
            String text = r.text();
            try {
                byte[] rr = Base64.getDecoder().decode(text.trim());
                if (rr.length > Watchtower.NONCE_LEN + Watchtower.TAG_LEN && !text.trim().startsWith("{")) {
                    byte[] nonce = java.util.Arrays.copyOfRange(rr, 0, 12);
                    byte[] sealed = java.util.Arrays.copyOfRange(rr, 12, rr.length);
                    // 错误体的事件名是 "body"（不带 sse: 前缀），seq 试 0/1
                    boolean decoded = false;
                    for (int si = 0; si < 2 && !decoded; si++) {
                        boolean sse = si == 1;
                        for (long seq = 0; seq <= 1; seq++) {
                            try {
                                byte[] aad = Watchtower.respAad(ctx, CHAT_PATH, seq, String.valueOf(r.status), "body", sse);
                                text = new String(Watchtower.open(s.key, nonce, sealed, aad), StandardCharsets.UTF_8);
                                decoded = true;
                                break;
                            } catch (Exception ignored) {}
                        }
                    }
                }
            } catch (Exception ignored) {}
            noteResponse(r, text, acc.uuid);
            throw new DiaException("dia HTTP " + r.status + ": " + trim(text, 400), r.status);
        }
        Brake.reset(acc.uuid);
        return out;
    }

    public static final class SseEvent {
        public String event;
        public String json;
    }

    /** 解析并解密 SSE 响应体。 */
    public static List<SseEvent> decryptEvents(ChatResult cr) {
        List<SseEvent> out = new ArrayList<>();
        String text = cr.response.text();
        String[] frames = text.split("\r?\n\r?\n");
        long seq = 0;
        String lastEvent = "";
        for (String frame : frames) {
            if (frame.trim().isEmpty()) continue;
            String event = lastEvent;
            StringBuilder data = new StringBuilder();
            lastEvent = "";
            for (String line : frame.split("\r?\n")) {
                if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                    lastEvent = event;
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5).trim());
                }
            }
            if (data.length() == 0) continue;
            String d = data.toString();
            if (d.equals("[DONE]")) continue;
            try {
                byte[] raw = Base64.getDecoder().decode(d);
                if (raw.length < Watchtower.NONCE_LEN + Watchtower.TAG_LEN) throw new Exception("short");
                byte[] nonce = java.util.Arrays.copyOfRange(raw, 0, Watchtower.NONCE_LEN);
                byte[] sealed = java.util.Arrays.copyOfRange(raw, Watchtower.NONCE_LEN, raw.length);
                String evName = event == null || event.isEmpty() ? "message" : event;
                byte[] aad = Watchtower.respAad(cr.ctx, CHAT_PATH, seq, "200", evName);
                byte[] pt = Watchtower.open(cr.key, nonce, sealed, aad);
                seq++;
                SseEvent ev = new SseEvent();
                ev.event = evName;
                ev.json = new String(pt, StandardCharsets.UTF_8);
                out.add(ev);
            } catch (Exception e) {
                seq++;
            }
        }
        return out;
    }

    // ---------------- login ----------------
    public static final class LoginBegin {
        public String email;
        public String state;
        public String redirectUrl;
    }

    public static String stateFromRedirect(String url) {
        try {
            java.net.URI u = java.net.URI.create(url);
            String q = u.getRawQuery();
            if (q != null) {
                String st = queryParam(q, "state");
                if (st != null && !st.isEmpty()) return st;
                String cont = queryParam(q, "continue");
                if (cont != null && !cont.isEmpty()) {
                    int qi = cont.indexOf('?');
                    if (qi >= 0) return queryParam(cont.substring(qi + 1), "state");
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static String queryParam(String q, String name) {
        for (String p : q.split("&")) {
            int i = p.indexOf('=');
            if (i > 0 && p.substring(0, i).equals(name)) {
                try { return java.net.URLDecoder.decode(p.substring(i + 1), "UTF-8"); } catch (Exception e) { return p.substring(i + 1); }
            }
        }
        return null;
    }

    public LoginBegin loginBegin(String email) throws Exception {
        email = email.trim();
        if (!email.contains("@")) throw new DiaException("需要一个邮箱");
        checkBrake(Brake.KEY_LOGIN);
        ensureCf(ACCOUNT_HOST, null, null);
        JSONObject body = new JSONObject();
        body.put("email", email);
        RawHttp.Response r = accountCall("POST", "/signin/method?embed_flow=true&rebrand=true", null, null, body);
        if (r.status != 200) {
            String bt = r.text();
            noteResponse(r, bt, Brake.KEY_LOGIN);
            throw new DiaException("signin/method HTTP " + r.status + ": " + trim(bt, 200), r.status);
        }
        JSONObject j = new JSONObject(r.text());
        JSONObject res = j.optJSONObject("result") != null ? j.getJSONObject("result") : j;
        JSONArray methods = res.optJSONArray("methods");
        if (methods != null) {
            for (int i = 0; i < methods.length(); i++) {
                JSONObject m = methods.optJSONObject(i);
                if (m == null) continue;
                JSONObject sso = m.optJSONObject("sso");
                String url = sso == null ? "" : sso.optString("redirectUrl", "");
                if (!url.isEmpty()) {
                    LoginBegin lb = new LoginBegin();
                    lb.email = email;
                    lb.redirectUrl = url;
                    lb.state = stateFromRedirect(url);
                    return lb;
                }
            }
        }
        throw new DiaException("这个邮箱没有返回 SSO 跳转地址（账号未开通 Dia？）");
    }

    /** 从粘贴的回调地址或裸 code 里解析 code/state。 */
    public static String[] parseCallback(String raw, String fallbackState) {
        String text = raw == null ? "" : raw.trim();
        String code = "", state = fallbackState == null ? "" : fallbackState;
        if (!text.isEmpty()) {
            String q = null;
            try {
                if (text.contains("://")) q = java.net.URI.create(text).getRawQuery();
                else if (text.contains("code=")) q = text.replaceFirst("^\\?", "");
            } catch (Exception ignored) {}
            if (q != null) {
                String c = queryParam(q, "code");
                String s = queryParam(q, "state");
                if (c != null && !c.isEmpty()) code = c.trim();
                if (s != null && !s.isEmpty()) state = s.trim();
            } else if (q == null) {
                code = text;
            }
        }
        return new String[]{code, state};
    }

    public Store.Account loginComplete(String email, String state, String callback) throws Exception {
        checkBrake(Brake.KEY_LOGIN);
        String[] cs = parseCallback(callback, state);
        String code = cs[0], st = cs[1];
        if (code.isEmpty()) throw new DiaException("回调里没有 code");
        Device dev = Device.generate();
        String blob = dev.signedBlob();
        JSONObject body = new JSONObject();
        body.put("code", code);
        body.put("state", st);
        body.put("email", email.trim());
        body.put("deviceId", dev.uuid);
        body.put("deviceSignature", blob);
        RawHttp.Response r = accountCall("POST", "/signin/initialAuth?embed_flow=true", null, dev, body);
        if (r.status != 200) {
            String bodyText = trim(r.text(), 300);
            noteResponse(r, bodyText, Brake.KEY_LOGIN);
            if (bodyText.contains("sso_state_expired")) {
                throw new DiaException("SSO 登录已过期（约 15 分钟有效）：请重新点「添加账号」获取新的登录链接，完成 Atlassian 登录后尽快粘贴回调地址", r.status);
            }
            throw new DiaException("initialAuth HTTP " + r.status + ": " + bodyText, r.status);
        }
        JSONObject j = new JSONObject(r.text());
        JSONObject res = j.optJSONObject("result") != null ? j.getJSONObject("result") : j;
        String tok = res.optString("token", "");
        if (tok.isEmpty()) throw new DiaException("没有拿到 token: " + trim(r.text(), 200));
        Store.Account acc = new Store.Account();
        acc.uuid = dev.uuid;
        acc.skHex = dev.skHex;
        acc.pkHex = dev.pkHex;
        acc.token = tok;
        acc.refreshToken = res.optString("refreshToken", "");
        acc.userID = res.optString("userID", "");
        acc.email = email.trim().isEmpty() ? Store.emailFromToken(tok) : email.trim();
        acc.telemetryId = Store.randomHex(32);
        acc.addedAt = Long.toString(System.currentTimeMillis());
        Brake.reset(Brake.KEY_LOGIN);
        return acc;
    }

    // ---------------- usage / quota ----------------
    public static final class Usage {
        public boolean ok;
        public String error = "";
        public String tier = "";
        public int usedPercent = -1;
        public int limitPercent = 100;
        public long periodEndsAt = 0;
        public long overallEndsAt = 0;
        public long overallStartsAt = 0;
    }

    /** POST /subscription/v2/usage —— 返回 trialLimit.currentSession 的百分比。 */
    public Usage fetchUsage(Store.Account acc) throws Exception {
        checkBrake(acc.uuid);
        Usage u = new Usage();
        String tok = ensureToken(acc);
        ensureCf(ACCOUNT_HOST, "Bearer " + tok, acc.device().signedHeader());
        Map<String, String> h = baseHeaders(tok, acc.device());
        h.put("Content-Type", "application/json");
        String ck = cookieHeader(ACCOUNT_HOST);
        if (ck != null) h.put("Cookie", ck);
        RawHttp.Response r = RawHttp.request(proxy, ACCOUNT_HOST, "POST", "/subscription/v2/usage", h, "{}".getBytes(StandardCharsets.UTF_8), 60000);
        storeCookies(ACCOUNT_HOST, r);
        if (r.status != 200) {
            String ut = r.text();
            noteResponse(r, ut, acc.uuid);
            throw new DiaException("usage HTTP " + r.status + ": " + trim(ut, 200), r.status);
        }
        JSONObject j = new JSONObject(r.text());
        JSONObject res = j.optJSONObject("result") != null ? j.getJSONObject("result") : j;
        JSONObject trial = res.optJSONObject("trialLimit");
        if (trial == null) { u.ok = true; return u; }
        u.tier = trial.optString("tier", "");
        JSONObject overall = trial.optJSONObject("overall");
        if (overall != null) {
            u.overallStartsAt = overall.optLong("startsAt", 0);
            u.overallEndsAt = overall.optLong("endsAt", 0);
        }
        JSONObject sess = trial.optJSONObject("currentSession");
        if (sess != null) {
            JSONObject period = sess.optJSONObject("period");
            if (period != null) u.periodEndsAt = period.optLong("endsAt", 0);
            JSONObject lim = sess.optJSONObject("usageLimitUnits");
            JSONObject used = sess.optJSONObject("usedUnits");
            if (lim != null) u.limitPercent = lim.optInt("minorUnits", 100);
            if (used != null) u.usedPercent = used.optInt("minorUnits", -1);
        }
        u.ok = true;
        return u;
    }

    private static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }
}
