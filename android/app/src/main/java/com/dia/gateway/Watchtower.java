package com.dia.gateway;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Dia Watchtower 端到端加密：ChaCha20-Poly1305 + 定长 AAD 拼接。
 * 与 magpie-dia/src/watchtower.mjs 逐字节一致。
 */
public final class Watchtower {
    public static final byte[] LABEL = "ai-watchtower/e2e/v1".getBytes(StandardCharsets.UTF_8);
    public static final int NONCE_LEN = 12;
    public static final int CONTEXT_LEN = 16;
    public static final int TAG_LEN = 16;
    private static final SecureRandom RND = new SecureRandom();

    private Watchtower() {}

    private static void u64(ByteArrayOutputStream o, long n) {
        for (int i = 7; i >= 0; i--) o.write((int) ((n >>> (i * 8)) & 0xff));
    }

    private static void lp(ByteArrayOutputStream o, byte[] b) {
        u64(o, b.length);
        o.write(b, 0, b.length);
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 请求 AAD：label ‖ 00 00 ‖ context ‖ "POST" ‖ path ‖ 16×00 ‖ "body" */
    public static byte[] reqAad(byte[] ctx, String path) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(LABEL, 0, LABEL.length);
        o.write(0x00);
        o.write(0x00);
        o.write(ctx, 0, ctx.length);
        lp(o, ascii("POST"));
        lp(o, ascii(path));
        o.write(new byte[16], 0, 16);
        lp(o, ascii("body"));
        return o.toByteArray();
    }

    /** 响应 AAD：label ‖ 00 01 ‖ context ‖ "POST" ‖ path ‖ seq ‖ status ‖ "sse:"+event */
    public static byte[] respAad(byte[] ctx, String path, long seq, String status, String event) {
        return respAad(ctx, path, seq, status, event, true);
    }

    /** sse=false 时事件名原样（非 200 的加密错误体事件名是 "body"，不带 sse: 前缀）。 */
    public static byte[] respAad(byte[] ctx, String path, long seq, String status, String event, boolean sse) {
        String ev = event == null ? "" : event;
        if (sse && !ev.startsWith("sse:")) ev = "sse:" + ev;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(LABEL, 0, LABEL.length);
        o.write(0x00);
        o.write(0x01);
        o.write(ctx, 0, ctx.length);
        lp(o, ascii("POST"));
        lp(o, ascii(path));
        u64(o, seq);
        lp(o, ascii(status));
        lp(o, ascii(ev));
        return o.toByteArray();
    }

    public static byte[] seal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) throws Exception {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("ChaCha20-Poly1305");
        c.init(javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "ChaCha20"),
                new javax.crypto.spec.IvParameterSpec(nonce));
        c.updateAAD(aad);
        return c.doFinal(plaintext);
    }

    public static byte[] open(byte[] key, byte[] nonce, byte[] sealed, byte[] aad) throws Exception {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("ChaCha20-Poly1305");
        c.init(javax.crypto.Cipher.DECRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "ChaCha20"),
                new javax.crypto.spec.IvParameterSpec(nonce));
        c.updateAAD(aad);
        return c.doFinal(sealed);
    }

    public static byte[] sealBody(byte[] plaintext, byte[] key, byte[] ctx, String path) throws Exception {
        byte[] nonce = new byte[NONCE_LEN];
        RND.nextBytes(nonce);
        byte[] blk = seal(key, nonce, plaintext, reqAad(ctx, path));
        byte[] out = new byte[nonce.length + blk.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(blk, 0, out, nonce.length, blk.length);
        return out;
    }

    public static byte[] randomCtx() {
        byte[] b = new byte[CONTEXT_LEN];
        RND.nextBytes(b);
        return b;
    }

    public static String contextHeader(byte[] ctx) {
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(ctx);
    }
}
