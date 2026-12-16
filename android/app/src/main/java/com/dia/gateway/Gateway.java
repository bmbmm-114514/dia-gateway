package com.dia.gateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地 OpenAI / Anthropic 兼容网关。
 *
 * 路由：
 *   GET  /v1/models
 *   POST /v1/chat/completions   （OpenAI，支持 stream）
 *   POST /v1/messages           （Anthropic，支持 stream）
 *   GET  /__status
 */
public final class Gateway {

    public static final int DEFAULT_PORT = 18902;
    /** 默认直连。需要代理时在 App 设置里填，如 http://127.0.0.1:7890 */
    public static final String DEFAULT_PROXY = "";
    private static final int TIMEOUT_MS = 600_000;

    private final DiaClient client;
    private final Store store;
    private final int port;
    private final String apiKey;
    private int rrCursor = 0;
    private ServerSocket server;
    private volatile boolean running;
    private volatile long lastOk, lastFail;
    private volatile String lastError = "";
    private volatile int okCount, failCount;

    public Gateway(DiaClient client, Store store, int port, String apiKey) {
        this.client = client;
        this.store = store;
        this.port = port;
        this.apiKey = apiKey == null ? "" : apiKey;
    }

    public void start() throws Exception {
        server = new ServerSocket(port, 50, java.net.InetAddress.getByName("0.0.0.0"));
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    Thread h = new Thread(() -> handle(s));
                    h.setDaemon(true);
                    h.start();
                } catch (Exception e) {
                    if (running) Lg.w("accept: " + e);
                }
            }
        }, "dia-gateway-accept");
        t.setDaemon(true);
        t.start();
        Lg.i("网关已启动 0.0.0.0:" + port);
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
    }

    public int port() { return port; }

    public String statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("port", port);
            o.put("ok", okCount);
            o.put("fail", failCount);
            o.put("last_error", lastError);
            o.put("has_account", store.current() != null);
            o.put("poll", store.isPoll());
            JSONArray arr = new JSONArray();
            for (String m : DiaClient.MODEL_IDS) arr.put(m);
            o.put("models", arr);
        } catch (Exception ignored) {}
        return o.toString();
    }

    // ------------------------------------------------------------ 连接处理

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(TIMEOUT_MS);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) { sock.close(); return; }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) { sock.close(); return; }
            String method = parts[0], target = parts[1];

            int contentLength = 0;
            String auth = "";
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    String k = line.substring(0, c).trim();
                    String v = line.substring(c + 1).trim();
                    if (k.equalsIgnoreCase("Content-Length")) {
                        try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                    } else if (k.equalsIgnoreCase("Authorization")) auth = v;
                    else if (k.equalsIgnoreCase("x-api-key")) auth = "x-api-key:" + v;
                }
            }
            byte[] body = new byte[0];
            if (contentLength > 0) {
                body = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int n = in.read(body, off, contentLength - off);
                    if (n < 0) break;
                    off += n;
                }
            }

            String path = target.split("\\?")[0];

            if (method.equals("GET") && path.startsWith("/__status")) {
                writeJson(out, 200, statusJson());
            } else if (method.equals("GET") && path.startsWith("/v1/models")) {
                if (!authOk(auth)) { writeJson(out, 401, "{\"error\":{\"message\":\"invalid api key\"}}"); sock.close(); return; }
                writeJson(out, 200, modelsJson());
            } else if (method.equals("POST") && path.startsWith("/v1/chat/completions")) {
                if (!authOk(auth)) { writeJson(out, 401, "{\"error\":{\"message\":\"invalid api key\"}}"); sock.close(); return; }
                handleOpenAi(out, body);
            } else if (method.equals("POST") && path.startsWith("/v1/messages")) {
                if (!authOk(auth)) { writeJson(out, 401, "{\"error\":{\"message\":\"invalid api key\"}}"); sock.close(); return; }
                handleAnthropic(out, body);
            } else {
                writeJson(out, 404, "{\"error\":{\"message\":\"not found\"}}");
            }
            out.flush();
            sock.close();
        } catch (Exception e) {
            Lg.w("handle: " + e);
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private boolean authOk(String auth) {
        if (apiKey.isEmpty()) return true;
        if (auth == null) return false;
        if (auth.startsWith("x-api-key:")) return auth.substring(10).trim().equals(apiKey);
        return auth.equals("Bearer " + apiKey) || auth.equals(apiKey);
    }

    private String modelsJson() {
        try {
            JSONArray data = new JSONArray();
            for (String m : DiaClient.MODEL_IDS) {
                JSONObject o = new JSONObject();
                o.put("id", m);
                o.put("object", "model");
                o.put("created", 0);
                o.put("owned_by", "dia");
                data.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("object", "list");
            root.put("data", data);
            return root.toString();
        } catch (Exception e) {
            return "{\"object\":\"list\",\"data\":[]}";
        }
    }

    // ------------------------------------------------------------ OpenAI 对话

    private void handleOpenAi(OutputStream out, byte[] body) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (Exception e) {
            writeJson(out, 400, "{\"error\":{\"message\":\"bad json\"}}");
            return;
        }
        String model = normalizeModel(req.optString("model", "claude-opus-5-5"));
        boolean stream = req.optBoolean("stream", false);
        try {
            JSONObject payload = buildPayload(model, openaiToAnthropic(req.optJSONArray("messages")), req);
            openChat(out, payload, model, stream, true);
        } catch (DiaClient.DiaException e) {
            failCount++;
            lastError = String.valueOf(e.getMessage());
            Lg.w("OpenAI 请求失败 [" + model + "]: " + e.getMessage());
            writeJson(out, 502, "{\"error\":{\"message\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}}");
        } catch (Exception e) {
            failCount++;
            lastError = String.valueOf(e);
            Lg.w("OpenAI 请求失败 [" + model + "]: " + e);
            writeJson(out, 502, "{\"error\":{\"message\":" + JSONObject.quote(String.valueOf(e)) + "}}");
        }
    }

    private static JSONObject buildPayload(String model, JSONObject converted, JSONObject req) throws Exception {
        JSONObject payload = new JSONObject();
        payload.put("model", model);
        int maxTok = req.optInt("max_tokens", 0);
        if (maxTok <= 0) maxTok = defaultOutput(model);
        payload.put("max_tokens", Math.min(maxTok, defaultOutput(model)));
        payload.put("stream", true);
        payload.put("messages", ensureEndsWithUser(repairToolPairs(converted.getJSONArray("messages"))));
        if (converted.has("system")) payload.put("system", converted.getString("system"));
        if (req.has("temperature") && !req.isNull("temperature")) {
            double t = req.optDouble("temperature", Double.NaN);
            if (!Double.isNaN(t)) payload.put("temperature", clampTemperature(t));
        }
        if (req.has("stop") && !req.isNull("stop")) payload.put("stop_sequences", req.opt("stop"));
        Object reqTc = req.has("tool_choice") && !req.isNull("tool_choice") ? req.opt("tool_choice") : null;
        if (!isToolChoiceNone(reqTc) && req.has("tools") && !req.isNull("tools")) {
            JSONArray tools = sanitizeTools(openaiToolsToAnthropic(req.optJSONArray("tools")));
            if (tools != null) {
                payload.put("tools", tools);
                Object tc = sanitizeToolChoice(reqTc, tools);
                if (tc != null) payload.put("tool_choice", tc);
            }
        }
        payload.put("thinking", new JSONObject().put("type", "adaptive").put("display", "summarized"));
        payload.put("output_config", new JSONObject().put("effort", "medium"));
        payload.put("metadata", metadata(Store.randomUuidUpper()));
        payload.put("anthropic_version", "vertex-2023-10-16");
        payload.put("feature", "clia");
        payload.put("sub_feature", "chat");
        payload.put("qos", "user_blocking");
        return payload;
    }

    private static JSONObject metadata(String sessionId) throws Exception {
        JSONObject meta = new JSONObject();
        JSONObject uid = new JSONObject();
        Store.Account cur = null;
        uid.put("device_id", "");
        uid.put("account_uuid", "");
        uid.put("session_id", sessionId);
        meta.put("user_id", uid.toString());
        return meta;
    }

    private static JSONObject metadataFor(Store.Account acc, String sessionId) throws Exception {
        JSONObject meta = new JSONObject();
        JSONObject uid = new JSONObject();
        uid.put("device_id", acc == null ? "" : acc.telemetryId);
        uid.put("account_uuid", "");
        uid.put("session_id", sessionId);
        meta.put("user_id", uid.toString());
        return meta;
    }

    private static int defaultOutput(String model) {
        for (int i = 0; i < DiaClient.MODEL_IDS.length; i++)
            if (DiaClient.MODEL_IDS[i].equals(model)) return DiaClient.MODEL_OUTPUT[i];
        return 32000;
    }

    /** 账号轮询：开启时每次请求按顺序取下一个账号（跳过无凭据账号），否则用当前账号。 */
    private synchronized Store.Account pickAccount() throws Exception {
        List<Store.Account> list = store.accounts();
        if (list.isEmpty()) return null;
        // 跳过处于上游风控冷却中的账号（冷却按账号隔离，其他账号照常可用）
        List<Store.Account> fresh = new ArrayList<>();
        for (Store.Account a : list) {
            if (a != null && !Brake.accountCooling(a.uuid)) fresh.add(a);
        }
        if (fresh.isEmpty()) {
            String msg = Brake.blockMessage(list.get(0).uuid);
            throw new DiaClient.DiaException(msg != null ? msg : "所有账号均处于上游风控冷却中", 470);
        }
        if (!store.isPoll()) {
            Store.Account cur = store.current();
            if (cur != null && !Brake.accountCooling(cur.uuid)) return cur;
            return fresh.get(0);
        }
        List<Store.Account> usable = new ArrayList<>();
        for (Store.Account a : fresh) {
            boolean hasTok = a.token != null && !a.token.isEmpty();
            boolean hasRef = a.refreshToken != null && !a.refreshToken.isEmpty();
            if (hasTok || hasRef) usable.add(a);
        }
        if (usable.isEmpty()) return fresh.get(0);
        int i = rrCursor % usable.size();
        rrCursor = (i + 1) % usable.size();
        return usable.get(i);
    }

    /**
     * 发一次 Dia 对话。openai=true 时输出 OpenAI SSE / JSON；否则输出 Anthropic SSE / JSON。
     */
    private void openChat(OutputStream out, JSONObject payload, String model, boolean stream, boolean openai) throws Exception {
        Store.Account acc = pickAccount();
        if (acc == null) throw new DiaClient.DiaException("还没有账号，请先在 App 里登录");
        // 填上当前账号的 telemetryId
        payload.put("metadata", metadataFor(acc, Store.randomUuidUpper()));
        DiaClient.ChatResult cr = client.openChat(acc, payload);
        okCount++;
        lastOk = System.currentTimeMillis();
        List<DiaClient.SseEvent> events = DiaClient.decryptEvents(cr);
        if (!openai) {
            writeAnthropicResult(out, events, model, stream);
            return;
        }
        if (!stream) {
            StringBuilder text = new StringBuilder();
            String finish = "stop";
            for (DiaClient.SseEvent ev : events) {
                try {
                    JSONObject d = new JSONObject(ev.json);
                    if (ev.event.equals("content_block_delta")) {
                        JSONObject delta = d.optJSONObject("delta");
                        if (delta != null && delta.optString("type").equals("text_delta")) text.append(delta.optString("text", ""));
                    } else if (ev.event.equals("message_delta")) {
                        JSONObject delta = d.optJSONObject("delta");
                        if (delta != null && delta.has("stop_reason")) {
                            String sr = delta.optString("stop_reason", "");
                            finish = sr.equals("tool_use") ? "tool_calls" : "stop";
                        }
                    }
                } catch (Exception ignored) {}
            }
            JSONObject msg = new JSONObject();
            msg.put("role", "assistant");
            msg.put("content", text.toString());
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("message", msg);
            choice.put("finish_reason", finish);
            JSONArray choices = new JSONArray();
            choices.put(choice);
            JSONObject root = new JSONObject();
            root.put("id", "chatcmpl-" + Store.randomHex(8));
            root.put("object", "chat.completion");
            root.put("created", System.currentTimeMillis() / 1000);
            root.put("model", model);
            root.put("choices", choices);
            writeJson(out, 200, root.toString());
            return;
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        String cmplId = "chatcmpl-" + Store.randomHex(8);
        long created = System.currentTimeMillis() / 1000;
        writeSse(out, openaiChunk(cmplId, created, model, null, "assistant", null));
        boolean finished = false;
        for (DiaClient.SseEvent ev : events) {
            try {
                JSONObject d = new JSONObject(ev.json);
                if (ev.event.equals("content_block_delta")) {
                    JSONObject delta = d.optJSONObject("delta");
                    if (delta != null && delta.optString("type").equals("text_delta")) {
                        String txt = delta.optString("text", "");
                        if (!txt.isEmpty()) writeSse(out, openaiChunk(cmplId, created, model, txt, null, null));
                    }
                } else if (ev.event.equals("message_delta")) {
                    JSONObject delta = d.optJSONObject("delta");
                    if (delta != null && delta.has("stop_reason")) {
                        String sr = delta.optString("stop_reason", "");
                        String fr = sr.equals("tool_use") ? "tool_calls" : "stop";
                        writeSse(out, openaiChunk(cmplId, created, model, null, null, fr));
                        finished = true;
                    }
                }
            } catch (Exception ignored) {}
        }
        if (!finished) writeSse(out, openaiChunk(cmplId, created, model, null, null, "stop"));
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void writeSse(OutputStream os, String s) throws Exception {
        os.write(s.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static String openaiChunk(String id, long created, String model, String content, String role, String finish) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("object", "chat.completion.chunk");
            o.put("created", created);
            o.put("model", model);
            JSONObject ch = new JSONObject();
            ch.put("index", 0);
            JSONObject d = new JSONObject();
            if (content != null && !content.isEmpty()) d.put("content", content);
            if (role != null) d.put("role", role);
            ch.put("delta", d);
            ch.put("finish_reason", finish == null ? JSONObject.NULL : finish);
            JSONArray arr = new JSONArray();
            arr.put(ch);
            o.put("choices", arr);
            return "data: " + o + "\n\n";
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------ Anthropic 对话

    private void handleAnthropic(OutputStream out, byte[] body) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (Exception e) {
            writeJson(out, 400, "{\"error\":{\"message\":\"bad json\"}}");
            return;
        }
        String model = normalizeModel(req.optString("model", "claude-opus-5-5"));
        boolean stream = !req.has("stream") || req.optBoolean("stream", true);
        try {
            JSONObject payload = new JSONObject();
            payload.put("model", model);
            payload.put("max_tokens", Math.min(req.optInt("max_tokens", 32000), defaultOutput(model)));
            payload.put("stream", true);
            payload.put("messages", ensureEndsWithUser(repairToolPairs(req.optJSONArray("messages") == null ? new JSONArray() : req.optJSONArray("messages"))));
            for (String k : new String[]{"system", "stop_sequences"}) {
                if (req.has(k) && !req.isNull(k)) payload.put(k, req.opt(k));
            }
            if (req.has("temperature") && !req.isNull("temperature")) {
                double t = req.optDouble("temperature", Double.NaN);
                if (!Double.isNaN(t)) payload.put("temperature", clampTemperature(t));
            }
            Object antTc = req.has("tool_choice") && !req.isNull("tool_choice") ? req.opt("tool_choice") : null;
            JSONArray antTools = isToolChoiceNone(antTc) ? null : sanitizeTools(req.optJSONArray("tools"));
            if (antTools != null) {
                payload.put("tools", antTools);
                Object tc = sanitizeToolChoice(antTc, antTools);
                if (tc != null) payload.put("tool_choice", tc);
            }
            payload.put("thinking", req.optJSONObject("thinking") != null ? req.optJSONObject("thinking")
                    : new JSONObject().put("type", "adaptive").put("display", "summarized"));
            payload.put("output_config", req.optJSONObject("output_config") != null ? req.optJSONObject("output_config")
                    : new JSONObject().put("effort", "medium"));
            payload.put("metadata", metadataFor(store.current(), Store.randomUuidUpper()));
            payload.put("anthropic_version", "vertex-2023-10-16");
            payload.put("feature", "clia");
            payload.put("sub_feature", "chat");
            payload.put("qos", "user_blocking");
            openChat(out, payload, model, stream, false);
        } catch (DiaClient.DiaException e) {
            failCount++;
            lastError = String.valueOf(e.getMessage());
            Lg.w("Anthropic 请求失败 [" + model + "]: " + e.getMessage());
            JSONObject err = new JSONObject();
            err.put("type", "error");
            JSONObject ed = new JSONObject();
            ed.put("type", "api_error");
            ed.put("message", String.valueOf(e.getMessage()));
            err.put("error", ed);
            writeJson(out, 502, err.toString());
        } catch (Exception e) {
            failCount++;
            lastError = String.valueOf(e);
            Lg.w("Anthropic 请求失败 [" + model + "]: " + e);
            writeJson(out, 502, "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":" + JSONObject.quote(String.valueOf(e)) + "}}");
        }
    }

    private void writeAnthropicResult(OutputStream out, List<DiaClient.SseEvent> events, String model, boolean stream) throws Exception {
        if (!stream) {
            JSONObject message = new JSONObject();
            message.put("id", "msg_" + Store.randomHex(8));
            message.put("type", "message");
            message.put("role", "assistant");
            message.put("model", model);
            message.put("stop_reason", "end_turn");
            message.put("stop_sequence", JSONObject.NULL);
            message.put("usage", new JSONObject().put("input_tokens", 0).put("output_tokens", 0));
            java.util.TreeMap<Integer, JSONObject> blocks = new java.util.TreeMap<>();
            StringBuilder text = new StringBuilder();
            for (DiaClient.SseEvent ev : events) {
                try {
                    JSONObject d = new JSONObject(ev.json);
                    if (ev.event.equals("content_block_start")) {
                        JSONObject cb = d.optJSONObject("content_block");
                        if (cb != null) blocks.put(d.optInt("index", 0), cb);
                    } else if (ev.event.equals("content_block_delta")) {
                        int idx = d.optInt("index", 0);
                        JSONObject delta = d.optJSONObject("delta");
                        JSONObject b = blocks.get(idx);
                        if (delta != null && b != null) {
                            String t = delta.optString("type", "");
                            if (t.equals("text_delta")) b.put("text", b.optString("text", "") + delta.optString("text", ""));
                            else if (t.equals("thinking_delta")) b.put("thinking", b.optString("thinking", "") + delta.optString("thinking", ""));
                            else if (t.equals("signature_delta")) b.put("signature", b.optString("signature", "") + delta.optString("signature", ""));
                            else if (t.equals("input_json_delta")) b.put("__json", b.optString("__json", "") + delta.optString("partial_json", ""));
                        }
                        if (delta != null && t_is_text(delta)) text.append(delta.optString("text", ""));
                    } else if (ev.event.equals("message_start")) {
                        JSONObject m = d.optJSONObject("message");
                        if (m != null) {
                            if (m.has("usage")) message.put("usage", m.get("usage"));
                            if (m.has("id")) message.put("id", m.optString("id", message.optString("id")));
                        }
                    } else if (ev.event.equals("message_delta")) {
                        JSONObject delta = d.optJSONObject("delta");
                        if (delta != null && delta.has("stop_reason")) message.put("stop_reason", delta.optString("stop_reason", "end_turn"));
                    }
                } catch (Exception ignored) {}
            }
            JSONArray arr = new JSONArray();
            for (JSONObject b : blocks.values()) {
                if (b.has("__json")) {
                    try { b.put("input", new JSONObject(b.optString("__json", "{}"))); } catch (Exception ignored) {}
                    b.remove("__json");
                }
                arr.put(b);
            }
            message.put("content", arr);
            writeJson(out, 200, message.toString());
            return;
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        for (DiaClient.SseEvent ev : events) {
            if (ev.event.equals("safety_check_result") || ev.event.equals("session_metadata")) continue;
            out.write(("event: " + ev.event + "\ndata: " + ev.json + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static boolean t_is_text(JSONObject delta) {
        return "text_delta".equals(delta.optString("type", ""));
    }

    // ------------------------------------------------------------ 协议转换

    /** OpenAI messages -> Anthropic messages + system。 */
    private static JSONObject openaiToAnthropic(JSONArray msgs) {
        List<String> system = new ArrayList<>();
        JSONArray out = new JSONArray();
        try {
            if (msgs != null) {
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m == null) continue;
                    String role = m.optString("role", "user");
                    Object content = m.opt("content");
                    if (role.equals("system") || role.equals("developer")) {
                        if (content instanceof String) system.add((String) content);
                        else if (content instanceof JSONArray) {
                            StringBuilder sb = new StringBuilder();
                            JSONArray a = (JSONArray) content;
                            for (int k = 0; k < a.length(); k++) {
                                JSONObject b = a.optJSONObject(k);
                                if (b != null) sb.append(b.optString("text", ""));
                            }
                            system.add(sb.toString());
                        }
                        continue;
                    }
                    if (role.equals("tool")) {
                        JSONObject block = new JSONObject();
                        block.put("type", "tool_result");
                        block.put("tool_use_id", m.optString("tool_call_id", ""));
                        block.put("content", content instanceof String ? content : String.valueOf(content));
                        JSONObject last = lastObj(out);
                        if (last != null && "user".equals(last.optString("role")) && last.optJSONArray("content") != null) {
                            last.getJSONArray("content").put(block);
                        } else {
                            JSONObject nu = new JSONObject();
                            nu.put("role", "user");
                            JSONArray arr = new JSONArray();
                            arr.put(block);
                            nu.put("content", arr);
                            out.put(nu);
                        }
                        continue;
                    }
                    JSONObject nm = new JSONObject();
                    nm.put("role", role.equals("assistant") ? "assistant" : "user");
                    if (role.equals("assistant")) {
                        JSONArray blocks = new JSONArray();
                        if (content instanceof String && !((String) content).isEmpty()) {
                            JSONObject tb = new JSONObject();
                            tb.put("type", "text");
                            tb.put("text", content);
                            blocks.put(tb);
                        }
                        JSONArray tcs = m.optJSONArray("tool_calls");
                        if (tcs != null) {
                            for (int k = 0; k < tcs.length(); k++) {
                                JSONObject tc = tcs.optJSONObject(k);
                                if (tc == null) continue;
                                JSONObject fn = tc.optJSONObject("function");
                                JSONObject tb = new JSONObject();
                                tb.put("type", "tool_use");
                                tb.put("id", tc.optString("id", "toolu_" + Store.randomHex(8)));
                                tb.put("name", fn == null ? "" : fn.optString("name", ""));
                                try {
                                    tb.put("input", new JSONObject(fn == null ? "{}" : fn.optString("arguments", "{}")));
                                } catch (Exception e) {
                                    tb.put("input", new JSONObject());
                                }
                                blocks.put(tb);
                            }
                        }
                        if (blocks.length() == 0) {
                            JSONObject tb = new JSONObject();
                            tb.put("type", "text");
                            tb.put("text", "");
                            blocks.put(tb);
                        }
                        nm.put("content", blocks);
                    } else {
                        if (content instanceof String) nm.put("content", content);
                        else if (content instanceof JSONArray) {
                            JSONArray blocks = new JSONArray();
                            JSONArray in = (JSONArray) content;
                            for (int k = 0; k < in.length(); k++) {
                                JSONObject b = in.optJSONObject(k);
                                if (b == null) continue;
                                String t = b.optString("type", "");
                                if (t.equals("image_url")) {
                                    JSONObject img = new JSONObject();
                                    img.put("type", "image");
                                    JSONObject src = new JSONObject();
                                    src.put("type", "url");
                                    src.put("url", b.optJSONObject("image_url") != null ? b.optJSONObject("image_url").optString("url", "") : "");
                                    img.put("source", src);
                                    blocks.put(img);
                                } else blocks.put(b);
                            }
                            nm.put("content", blocks);
                        } else nm.put("content", String.valueOf(content));
                    }
                    out.put(nm);
                }
            }
        } catch (Exception ignored) {}
        JSONObject r = new JSONObject();
        try {
            if (!system.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String s : system) {
                    if (sb.length() > 0) sb.append("\n\n");
                    sb.append(s);
                }
                r.put("system", sb.toString());
            }
            r.put("messages", out);
        } catch (Exception ignored) {}
        return r;
    }

    private static JSONObject lastObj(JSONArray a) {
        if (a == null || a.length() == 0) return null;
        return a.optJSONObject(a.length() - 1);
    }

    // Dia 上游只认固定工具名白名单，名单外工具名会让整单请求 400（unrecognized tool）。
    private static final java.util.Set<String> ALLOWED_TOOLS = new java.util.HashSet<>(java.util.Arrays.asList(
            "AskUserQuestion", "Bash", "Edit", "Glob", "Grep", "PowerShell", "Read", "Skill", "Task",
            "TodoWrite", "ToolSearch", "Write", "DeferredToolPlaceholder",
            "mcp__dia-tools__fetch_web_content", "mcp__dia-tools__lookup_person", "mcp__dia-tools__open_tabs",
            "mcp__dia-tools__read_chat", "mcp__dia-tools__read_tabs", "mcp__dia-tools__search_chats",
            "mcp__dia-tools__search_dia_product_knowledge", "mcp__dia-tools__search_history",
            "mcp__dia-tools__search_web", "mcp__dia-tools__upload_artifact"
    ));

    /** 过滤 tools 到上游白名单；返回 null 表示不发 tools。 */
    private static JSONArray sanitizeTools(JSONArray tools) {
        if (tools == null) return null;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            String name = t.optString("name", "");
            if (ALLOWED_TOOLS.contains(name)) kept.put(t);
            else Lg.w("dropped unsupported tool: " + name);
        }
        return kept.length() == 0 ? null : kept;
    }

    private static boolean isToolChoiceNone(Object tc) {
        if (tc == null) return false;
        if (tc instanceof String) return "none".equals(tc);
        if (tc instanceof JSONObject) return "none".equals(((JSONObject) tc).optString("type", ""));
        return false;
    }

    /** 规整 tool_choice；返回 null 表示不发 tool_choice。 */
    private static Object sanitizeToolChoice(Object tc, JSONArray kept) {
        if (tc == null) return null;
        try {
            if (tc instanceof String) {
                String s = (String) tc;
                if ("auto".equals(s) || "none".equals(s)) return null;
                if ("required".equals(s)) return new JSONObject().put("type", "any");
                return tc;
            }
            if (tc instanceof JSONObject) {
                JSONObject o = (JSONObject) tc;
                String type = o.optString("type", "");
                if ("none".equals(type)) return null;
                if ("tool".equals(type)) {
                    String name = o.optString("name", "");
                    boolean ok = false;
                    if (kept != null) {
                        for (int i = 0; i < kept.length(); i++) {
                            JSONObject k = kept.optJSONObject(i);
                            if (k != null && name.equals(k.optString("name", ""))) { ok = true; break; }
                        }
                    }
                    if (!ok) return null;
                }
            }
        } catch (Exception ignored) {}
        return tc;
    }

    private static boolean hasToolResult(JSONArray blocks) {
        if (blocks == null) return false;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject b = blocks.optJSONObject(i);
            if (b != null && "tool_result".equals(b.optString("type", ""))) return true;
        }
        return false;
    }

    /** 修 tool_use / tool_result 配对：孤儿 tool_result 丢掉，缺结果的 tool_use 补一条错误结果。 */
    private static JSONArray repairToolPairs(JSONArray messages) {
        if (messages == null) return new JSONArray();
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null) list.add(m);
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < list.size(); i++) {
            JSONObject msg = list.get(i);
            JSONArray blocks = msg.optJSONArray("content");
            if (blocks == null) { out.put(msg); continue; }
            String role = msg.optString("role", "");
            if ("assistant".equals(role)) {
                out.put(msg);
                JSONArray toolUses = new JSONArray();
                for (int k = 0; k < blocks.length(); k++) {
                    JSONObject b = blocks.optJSONObject(k);
                    if (b != null && "tool_use".equals(b.optString("type", ""))) toolUses.put(b);
                }
                if (toolUses.length() == 0) continue;
                JSONObject next = (i + 1 < list.size()) ? list.get(i + 1) : null;
                JSONArray nextBlocks = next == null ? null : next.optJSONArray("content");
                java.util.Set<String> answered = new java.util.HashSet<>();
                if (nextBlocks != null) {
                    for (int k = 0; k < nextBlocks.length(); k++) {
                        JSONObject b = nextBlocks.optJSONObject(k);
                        if (b != null && "tool_result".equals(b.optString("type", ""))) answered.add(b.optString("tool_use_id", ""));
                    }
                }
                JSONArray patch = new JSONArray();
                for (int k = 0; k < toolUses.length(); k++) {
                    JSONObject b = toolUses.optJSONObject(k);
                    if (b == null || answered.contains(b.optString("id", ""))) continue;
                    try {
                        JSONObject pr = new JSONObject();
                        pr.put("type", "tool_result");
                        pr.put("tool_use_id", b.optString("id", ""));
                        pr.put("content", "(没有拿到这个工具的返回)");
                        pr.put("is_error", true);
                        patch.put(pr);
                    } catch (Exception ignored) {}
                }
                if (patch.length() == 0) continue;
                if (next != null && "user".equals(next.optString("role", "")) && hasToolResult(nextBlocks)) {
                    for (int k = 0; k < patch.length(); k++) nextBlocks.put(patch.opt(k));
                } else {
                    try {
                        JSONObject um = new JSONObject();
                        um.put("role", "user");
                        um.put("content", patch);
                        list.add(i + 1, um);
                    } catch (Exception ignored) {}
                }
                continue;
            }
            if ("user".equals(role) && hasToolResult(blocks)) {
                JSONObject prev = out.length() > 0 ? out.optJSONObject(out.length() - 1) : null;
                java.util.Set<String> prevIds = new java.util.HashSet<>();
                if (prev != null) {
                    JSONArray pb = prev.optJSONArray("content");
                    if (pb != null) {
                        for (int k = 0; k < pb.length(); k++) {
                            JSONObject b = pb.optJSONObject(k);
                            if (b != null && "tool_use".equals(b.optString("type", ""))) prevIds.add(b.optString("id", ""));
                        }
                    }
                }
                JSONArray kept = new JSONArray();
                for (int k = 0; k < blocks.length(); k++) {
                    JSONObject b = blocks.optJSONObject(k);
                    if (b == null) { kept.put(b); continue; }
                    if ("tool_result".equals(b.optString("type", "")) && !prevIds.contains(b.optString("tool_use_id", ""))) continue;
                    kept.put(b);
                }
                if (kept.length() == 0) continue;
                try { msg.put("content", kept); } catch (Exception ignored) {}
                out.put(msg);
                continue;
            }
            out.put(msg);
        }
        return out;
    }

    /** 上游 claude-opus-4-6 等不支持 assistant 预填充：消息必须以 user 结尾。 */
    private static JSONArray ensureEndsWithUser(JSONArray messages) {
        if (messages == null || messages.length() == 0) return messages;
        JSONObject last = messages.optJSONObject(messages.length() - 1);
        if (last != null && "assistant".equals(last.optString("role", ""))) {
            try {
                JSONObject u = new JSONObject();
                u.put("role", "user");
                u.put("content", "继续");
                messages.put(u);
            } catch (Exception ignored) {}
        }
        return messages;
    }

    /** Anthropic/Vertex 温度范围 0..1（OpenAI 0..2），超出会被上游 400。 */
    private static double clampTemperature(double t) {
        if (t < 0) return 0;
        if (t > 1) return 1;
        return t;
    }

    private static JSONArray openaiToolsToAnthropic(JSONArray tools) {
        if (tools == null) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            String name = fn != null ? fn.optString("name", "") : t.optString("name", "");
            if (name.isEmpty()) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("name", name);
                o.put("description", fn != null ? fn.optString("description", "") : t.optString("description", ""));
                Object schema = fn != null ? fn.opt("parameters") : t.opt("input_schema");
                if (schema == null) {
                    schema = new JSONObject().put("type", "object").put("properties", new JSONObject());
                }
                o.put("input_schema", schema);
                out.put(o);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static String normalizeModel(String model) {
        String m = model == null ? "" : model.trim();
        if (m.startsWith("dia/")) m = m.substring(4);
        for (String id : DiaClient.MODEL_IDS) if (id.equals(m)) return m;
        return "claude-opus-5-5";
    }

    // ------------------------------------------------------------ IO 工具

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeJson(OutputStream out, int code, String json) throws Exception {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 429: return "Too Many Requests";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "OK";
        }
    }
}
