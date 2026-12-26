package com.ecommerce.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * v2 通道的摘要与随机凭证工具。runOwner 只在首次创建 run 的响应中出现，
 * 数据库只保存其 SHA-256 十六进制摘要。
 */
public final class V2Hashes {

    private static final SecureRandom RANDOM = new SecureRandom();

    private V2Hashes() {
    }

    public static String sha256Hex(String value) {
        return sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 32 字节安全随机数的 base64url（无填充），共 43 字符。 */
    public static String newRunOwner() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 稳定购买意图：om2_ + 24 字节安全随机数的小写十六进制，共 52 字符。 */
    public static String newPurchaseIntentKey() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return "om2_" + java.util.HexFormat.of().formatHex(bytes);
    }

    /** 恒定时间比较，长度不同直接为 false，不泄露前缀信息。 */
    public static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }
}
