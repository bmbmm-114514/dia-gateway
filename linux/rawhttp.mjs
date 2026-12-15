/**
 * 极简 raw HTTP/1.1 over TLS-tunnel 客户端。
 * 经验：Node 的 http.request 经 Tunnel 发到 Cloudflare 会被 403/301（细节不明），
 * 而完全手写请求字节 200 OK —— 所以用最原始的方式。
 */
import tls from "node:tls";
import http from "node:http";
import { PassThrough } from "node:stream";

export function connectTunnel(proxyUrl, host, port = 443) {
  return new Promise((resolve, reject) => {
    // 空 proxyUrl = 直连（不经代理）
    if (!proxyUrl) {
      const s = tls.connect({ host, port, servername: host });
      s.once("secureConnect", () => resolve(s));
      s.once("error", reject);
      return;
    }
    const p = new URL(proxyUrl);
    const req = http.request({
      host: p.hostname, port: Number(p.port) || 80, method: "CONNECT",
      path: `${host}:${port}`,
      headers: { Host: `${host}:${port}` },
    });
    req.setTimeout(25000, () => req.destroy(new Error("proxy CONNECT timeout")));
    req.on("connect", (res, socket) => {
      if (res.statusCode !== 200) { socket.destroy(); reject(new Error(`proxy CONNECT ${res.statusCode}`)); return; }
      const s = tls.connect({ socket, servername: host });
      s.once("secureConnect", () => resolve(s));
      s.once("error", reject);
    });
    req.on("error", reject);
    req.end();
  });
}

/** 读一个 HTTP 响应头。返回 {status, headers, rest: Buffer(已读但属于 body 的部分)} */
function readHead(sock) {
  return new Promise((resolve, reject) => {
    let buf = Buffer.alloc(0);
    const onData = (d) => {
      buf = Buffer.concat([buf, d]);
      const i = buf.indexOf("\r\n\r\n");
      if (i === -1) return;
      cleanup();
      const head = buf.subarray(0, i).toString("latin1").split("\r\n");
      const m = /^HTTP\/\d\.\d\s+(\d+)/.exec(head[0] || "");
      const status = m ? Number(m[1]) : 0;
      const headers = {};
      for (const line of head.slice(1)) {
        const c = line.indexOf(":");
        if (c === -1) continue;
        const k = line.slice(0, c).trim().toLowerCase();
        const v = line.slice(c + 1).trim();
        if (headers[k] !== undefined) headers[k] = [].concat(headers[k], v);
        else headers[k] = v;
      }
      sock.pause();
      resolve({ status, headers, rest: buf.subarray(i + 4) });
    };
    const onErr = (e) => { cleanup(); reject(e); };
    const onEnd = () => { cleanup(); reject(new Error("socket ended before headers")); };
    const cleanup = () => {
      sock.off("data", onData); sock.off("error", onErr); sock.off("end", onEnd);
    };
    sock.on("data", onData);
    sock.on("error", onErr);
    sock.on("end", onEnd);
  });
}

/** 把 chunked 解码成普通流 */
function decodeChunked(sock, initial) {
  const out = new PassThrough();
  let buf = initial || Buffer.alloc(0);
  let done = false;
  let need = -1;      // 下一块需要多少字节（data 模式）；-1 表示在读 size 行；-2 等在 0 块的结束 CRLF
  const emit = (b) => { if (b.length) out.write(b); };

  function feed() {
    for (;;) {
      if (need === -1) {
        const i = buf.indexOf("\r\n");
        if (i === -1) return;
        const line = buf.subarray(0, i).toString("latin1").split(";")[0].trim();
        const sz = parseInt(line, 16);
        if (!Number.isFinite(sz)) { out.destroy(new Error("bad chunk size")); return; }
        buf = buf.subarray(i + 2);
        if (sz === 0) { need = -2; continue; }
        need = sz;
      }
      if (need === -2) {
        // 0 块之后：可选 trailer 行，最后以空行结束
        const j = buf.indexOf("\r\n");
        if (j === -1) return;
        if (j === 0) { done = true; out.end(); return; }
        buf = buf.subarray(j + 2);
        continue;
      }
      if (buf.length < need + 2) return;   // 等更多
      emit(buf.subarray(0, need));
      buf = buf.subarray(need + 2);
      need = -1;
    }
  }

  const onData = (d) => { buf = Buffer.concat([buf, d]); feed(); };
  const onEnd = () => { if (!done) { done = true; out.end(); } };
  sock.on("data", onData);
  sock.on("end", onEnd);
  sock.on("error", (e) => out.destroy(e));
  sock.resume();
  feed();
  return out;
}

/** 读 Content-Length body */
function readFixed(sock, len, initial) {
  const out = new PassThrough();
  let remaining = len;
  let ended = false;
  const finish = () => {
    if (ended) return;
    ended = true;
    sock.off("data", onData);
    sock.off("end", onEnd);
    sock.off("error", onErr);
    out.end();
  };
  const feed = (chunk) => {
    if (ended || !chunk.length) return;
    let take = chunk;
    if (take.length > remaining) take = take.subarray(0, remaining);
    remaining -= take.length;
    if (take.length) out.write(take);
    if (remaining <= 0) finish();
  };
  const onData = (d) => feed(Buffer.from(d));
  const onEnd = () => { if (!ended) finish(); };
  const onErr = (e) => { if (!ended) { ended = true; out.destroy(e); } };
  sock.on("data", onData);
  sock.on("end", onEnd);
  sock.on("error", onErr);
  if (initial && initial.length) feed(Buffer.from(initial));
  else if (remaining <= 0) finish();
  sock.resume();
  return out;
}

/** 读直到连接关闭 */
function readToEnd(sock, initial) {
  const out = new PassThrough();
  if (initial && initial.length) out.write(Buffer.from(initial));
  sock.on("data", (d) => out.write(d));
  sock.on("end", () => out.end());
  sock.on("error", (e) => out.destroy(e));
  sock.resume();
  return out;
}

/**
 * 原始 raw HTTP/1.1 请求。
 * 返回 { status, headers, body: 可读流(PassThrough，挂监听前写入也会缓冲), destroy() }
 */
export async function rawRequest(proxyUrl, host, method, path, headers = {}, body = null) {
  const sock = await connectTunnel(proxyUrl, host, 443);
  const hdrs = { Host: host };
  for (const [k, v] of Object.entries(headers)) hdrs[k] = v;
  if (body != null) hdrs["Content-Length"] = String(body.length);
  let headStr = `${method} ${path} HTTP/1.1\r\n`;
  for (const [k, v] of Object.entries(hdrs)) headStr += `${k}: ${v}\r\n`;
  headStr += "\r\n";
  sock.write(headStr);
  if (body != null && body.length) sock.write(body);

  const { status, headers: rh, rest } = await readHead(sock);
  const te = String(rh["transfer-encoding"] || "").toLowerCase();
  let bodyEv;
  if (te.includes("chunked")) bodyEv = decodeChunked(sock, rest);
  else if (rh["content-length"] !== undefined) bodyEv = readFixed(sock, Number(rh["content-length"]), rest);
  else bodyEv = readToEnd(sock, rest);

  return {
    status, headers: rh, body: bodyEv,
    destroy() { try { sock.destroy(); } catch {} },
  };
}

export function readBodyAll(bodyEv, timeoutMs = 60000) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let done = false;
    const t = setTimeout(() => { if (!done) { done = true; reject(new Error("readBodyAll timeout")); } }, timeoutMs);
    bodyEv.on("data", (c) => chunks.push(Buffer.from(c)));
    bodyEv.on("end", () => { if (!done) { done = true; clearTimeout(t); resolve(Buffer.concat(chunks)); } });
    bodyEv.on("error", (e) => { if (!done) { done = true; clearTimeout(t); reject(e); } });
  });
}
