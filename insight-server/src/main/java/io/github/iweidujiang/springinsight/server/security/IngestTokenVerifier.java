package io.github.iweidujiang.springinsight.server.security;

import io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 核对上报口令。写了校验值时只比对 SHA-256，不再用明文那一项。
 *
 * @author 苏渡苇
 * @since 2026-12-15
 */
public final class IngestTokenVerifier {

    private IngestTokenVerifier() {
    }

    /**
     * 业务侧送来的口令是否通过。
     *
     * @param properties 安全配置
     * @param provided   请求里的口令；可空
     * @return 通过时为 true
     */
    public static boolean matches(InsightServerSecurityProperties properties, String provided) {
        String actual = provided == null ? "" : provided.trim();
        if (properties != null && properties.isIngestTokenHashConfigured()) {
            return InsightTokenSupport.equalsConstantTime(
                    properties.normalizedIngestTokenHash(), sha256Hex(actual));
        }
        String expected = properties == null ? "" : properties.normalizedIngestToken();
        return InsightTokenSupport.equalsConstantTime(expected, actual);
    }

    /**
     * 口令的 SHA-256，小写十六进制。
     *
     * @param token 口令原文；空串也可算
     * @return 64 位十六进制
     */
    static String sha256Hex(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((token == null ? "" : token).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >> 4) & 0xF, 16));
                hex.append(Character.forDigit(value & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
