package com.prismgate.gateway.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * API Key 生成、哈希与脱敏工具类。
 */
public final class ApiKeyHashUtils {

    public static final String PLATFORM_KEY_PREFIX = "pg-sk-";
    private static final String RANDOM_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int RANDOM_TOKEN_LENGTH = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private ApiKeyHashUtils() {
    }

    /**
     * 生成带平台前缀（pg-sk-）的随机 32 位 API Key 明文。
     */
    public static String generateApiKey() {
        StringBuilder sb = new StringBuilder(PLATFORM_KEY_PREFIX.length() + RANDOM_TOKEN_LENGTH);
        sb.append(PLATFORM_KEY_PREFIX);
        for (int i = 0; i < RANDOM_TOKEN_LENGTH; i++) {
            sb.append(RANDOM_ALPHABET.charAt(SECURE_RANDOM.nextInt(RANDOM_ALPHABET.length())));
        }
        return sb.toString();
    }

    public static String sha256Hex(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] encoded = digest.digest(rawApiKey.trim().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(encoded);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法支持", e);
        }
    }

    public static String maskPrefix(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return "";
        }
        String trimmed = rawApiKey.trim();
        if (trimmed.length() <= 10) {
            return trimmed + "...";
        }
        return trimmed.substring(0, 10) + "...";
    }
}
