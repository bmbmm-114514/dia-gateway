package com.dia.gateway;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 经 HTTP 代理（CONNECT 隧道）发送手写的 HTTP/1.1 请求。
 *
 * 为什么要手写：Node 的 https.request 经隧道打 Cloudflare 会 403，完全手写的字节流 200；
 * Java 的 HttpURLConnection 走代理同样被 470 counterabuse（实测），
 * 而同样的 CONNECT + TLS + 手写字节在 Java 里也能拿到 200。
 */
public final class RawHttp {

    public static final class Response {
        public int status;
        public Map<String, String> headers = new LinkedHashMap<>();
        public List<String> setCookie = new ArrayList<>();
        public byte[] body = new byte[0];

        public String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    private RawHttp() {}

    /** 规整代理地址：空→""；纯数字端口→http://127.0.0.1:端口；无协议→补 http://。 */
    public static String normalizeProxy(String proxy) {
        if (proxy == null) return "";
        String p = proxy.trim();
        if (p.isEmpty()) return "";
        if (p.matches("^\\d+$")) p = "http://127.0.0.1:" + p;
        if (!p.contains("://")) p = "http://" + p;
        return p;
    }

    /** 代理地址，比如 "http://127.0.0.1:7890"。空则直连；格式不对抛 IllegalArgumentException。 */
    public static String[] parseProxy(String proxy) {
        String p = normalizeProxy(proxy);
        if (p.isEmpty()) return null;
        try {
            java.net.URI u = java.net.URI.create(p);
            String host = u.getHost();
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (host == null || host.isEmpty()) throw new IllegalArgumentException("missing host");
            if (!scheme.equals("http") && !scheme.equals("https")) throw new IllegalArgumentException("bad scheme");
            int port = u.getPort() > 0 ? u.getPort() : (scheme.equals("https") ? 443 : 80);
            return new String[]{host, Integer.toString(port)};
        } catch (Exception e) {
            throw new IllegalArgumentException("代理地址格式不对（应形如 http://127.0.0.1:7890）：" + proxy);
        }
    }

    private static Socket openSocket(String host, int port, String[] proxy, int timeoutMs) throws Exception {
        Socket raw;
        if (proxy != null) {
            raw = new Socket();
            raw.connect(new InetSocketAddress(proxy[0], Integer.parseInt(proxy[1])), timeoutMs);
            raw.setSoTimeout(timeoutMs);
            OutputStream os = raw.getOutputStream();
            String req = "CONNECT " + host + ":" + port + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\n\r\n";
            os.write(req.getBytes(StandardCharsets.ISO_8859_1));
            os.flush();
            // 读响应头直到空行
            InputStream in = raw.getInputStream();
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int state = 0, c;
            while ((c = in.read()) != -1) {
                hb.write(c);
                if (state == 0 && c == '\r') state = 1;
                else if (state == 1 && c == '\n') state = 2;
                else if (state == 2 && c == '\r') state = 3;
                else if (state == 3 && c == '\n') break;
                else state = (c == '\r') ? 1 : 0;
                if (hb.size() > 32768) throw new Exception("proxy CONNECT header too large");
            }
            String head = hb.toString("ISO-8859-1");
            if (!head.startsWith("HTTP/1.") || !head.contains(" 200")) {
                raw.close();
                throw new Exception("proxy CONNECT failed: " + head.split("\r\n")[0]);
            }
        } else {
            raw = new Socket();
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            raw.setSoTimeout(timeoutMs);
        }
        raw.setSoTimeout(timeoutMs);
        SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                .createSocket(raw, host, port, true);
        ssl.setSoTimeout(timeoutMs);
        try {
            SSLParameters p = ssl.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(new javax.net.ssl.SNIHostName(host)));
            ssl.setSSLParameters(p);
        } catch (Exception ignored) {}
        ssl.startHandshake();
        return ssl;
    }

    /**
     * 发请求并读完响应体。
     * @param headers 按插入顺序发送；Host 自动补
     */
    public static Response request(String proxyUrl, String host, String method, String path,
                                   Map<String, String> headers, byte[] body, int timeoutMs) throws Exception {
        String[] proxy = parseProxy(proxyUrl);
        Socket sock = null;
        try {
            sock = openSocket(host, 443, proxy, timeoutMs);
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(host).append("\r\n");
            boolean hasConn = false, hasHost = false;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    String k = e.getKey();
                    if (k == null || e.getValue() == null) continue;
                    if (k.equalsIgnoreCase("connection")) hasConn = true;
                    if (k.equalsIgnoreCase("host")) hasHost = true;
                    sb.append(k).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            if (!hasHost) { /* already wrote Host */ }
            if (body != null) sb.append("Content-Length: ").append(body.length).append("\r\n");
            if (!hasConn) sb.append("Connection: close\r\n");
            sb.append("\r\n");
            OutputStream os = sock.getOutputStream();
            os.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null && body.length > 0) os.write(body);
            os.flush();

            InputStream in = sock.getInputStream();
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int state = 0, c;
            while ((c = in.read()) != -1) {
                headBuf.write(c);
                if (state == 0 && c == '\r') state = 1;
                else if (state == 1 && c == '\n') state = 2;
                else if (state == 2 && c == '\r') state = 3;
                else if (state == 3 && c == '\n') break;
                else state = (c == '\r') ? 1 : 0;
                if (headBuf.size() > 131072) throw new Exception("response header too large");
            }
            String headStr = headBuf.toString("ISO-8859-1");
            Response r = new Response();
            String[] lines = headStr.split("\r\n");
            if (lines.length == 0 || !lines[0].startsWith("HTTP/")) throw new Exception("bad response: " + headStr.substring(0, Math.min(120, headStr.length())));
            String[] sp = lines[0].split(" ");
            r.status = sp.length > 1 ? Integer.parseInt(sp[1].trim()) : 0;
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx <= 0) continue;
                String k = lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT);
                String v = lines[i].substring(idx + 1).trim();
                r.headers.put(k, v);
                if (k.equals("set-cookie")) r.setCookie.add(v);
            }

            String te = r.headers.get("transfer-encoding");
            ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream();
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                readChunked(in, bodyBuf);
            } else if (r.headers.get("content-length") != null) {
                int len = Integer.parseInt(r.headers.get("content-length").trim());
                byte[] b = new byte[8192];
                int left = len;
                while (left > 0) {
                    int n = in.read(b, 0, Math.min(b.length, left));
                    if (n < 0) break;
                    bodyBuf.write(b, 0, n);
                    left -= n;
                }
            } else {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bodyBuf.write(b, 0, n);
            }
            r.body = bodyBuf.toByteArray();
            // gzip 解一下（Cloudflare 有时压缩）
            String ce = r.headers.get("content-encoding");
            if (ce != null && ce.toLowerCase(Locale.ROOT).contains("gzip") && r.body.length > 2
                    && (r.body[0] & 0xff) == 0x1f && (r.body[1] & 0xff) == 0x8b) {
                try {
                    java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(r.body));
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = gz.read(b)) > 0) out.write(b, 0, n);
                    r.body = out.toByteArray();
                } catch (Exception ignored) {}
            }
            return r;
        } finally {
            if (sock != null) try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 65536) break;
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("ISO-8859-1");
    }

    private static void readChunked(InputStream in, ByteArrayOutputStream out) throws Exception {
        for (;;) {
            String line = readLine(in);
            if (line == null) return;
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            line = line.trim();
            if (line.isEmpty()) continue;
            int sz;
            try { sz = Integer.parseInt(line, 16); } catch (Exception e) { return; }
            if (sz == 0) return;
            byte[] b = new byte[8192];
            int left = sz;
            while (left > 0) {
                int n = in.read(b, 0, Math.min(b.length, left));
                if (n < 0) return;
                out.write(b, 0, n);
                left -= n;
            }
            readLine(in); // trailing CRLF
        }
    }
}
