package com.dia.gateway;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Dia 设备身份：Ed25519 种子 + 大写 UUID。
 * 签名块：base64( hex(时间戳毫秒的十进制字符串) | hex(签名) | hex(公钥) )
 * 签名内容："<UUID>|<ts>"。
 */
public final class Device {
    public final String uuid;
    public final String skHex;
    public final String pkHex;

    public Device(String uuid, String skHex, String pkHex) {
        this.uuid = uuid;
        this.skHex = skHex;
        this.pkHex = pkHex;
    }

    public static Device generate() {
        byte[] seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        Ed25519PrivateKeyParameters priv = new Ed25519PrivateKeyParameters(seed, 0);
        byte[] pub = priv.generatePublicKey().getEncoded();
        String uuid = java.util.UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT);
        return new Device(uuid, hex(seed), hex(pub));
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    /** 每次请求重新签：时间戳随请求变。 */
    public String signedBlob() {
        long ts = System.currentTimeMillis();
        String tsStr = Long.toString(ts);
        Ed25519PrivateKeyParameters priv = new Ed25519PrivateKeyParameters(unhex(skHex), 0);
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, priv);
        byte[] msg = (uuid + "|" + tsStr).getBytes(StandardCharsets.UTF_8);
        signer.update(msg, 0, msg.length);
        byte[] sig = signer.generateSignature();
        String tsHex = hex(tsStr.getBytes(StandardCharsets.UTF_8));
        String inner = tsHex + "|" + hex(sig) + "|" + pkHex;
        return Base64.getEncoder().encodeToString(inner.getBytes(StandardCharsets.UTF_8));
    }

    public String signedHeader() {
        return uuid + ":" + signedBlob();
    }
}
