package com.ai.agentlearning.config;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 当前 MCP Server 的身份协议。仅为 MemoryIdentity 已认证且显式绑定的账号签名。 */
final class McpCallerToken {
    private McpCallerToken() {}

    static String forSubject(String subject, McpProperties.Client properties) {
        if (subject == null || !subject.startsWith("ltm-")) return null;
        Long userId = properties.userIds().get(subject.substring("ltm-".length()));
        String secret = properties.callerSecret();
        if (userId == null || userId <= 0 || secret == null || secret.isBlank()) return null;
        return sign(userId, secret);
    }

    static String sign(long userId, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(Long.toString(userId).getBytes(StandardCharsets.UTF_8));
            return userId + ":" + HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }
}
