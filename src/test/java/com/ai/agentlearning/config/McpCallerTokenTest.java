package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link McpCallerToken} 单元测试：确保签出的 callerToken 能被 mcp-test-server 校验通过。
 *
 * <p>测试用与服务端 {@code CallerAuth.sign} 独立重写的一份实现算期望值，形成交叉验证——
 * 若某天本类或服务端改了编码/摘要格式，测试会立刻失败，而不是等到联调时才发现签名对不上。
 */
class McpCallerTokenTest {

    /** 与服务端一致的默认演示密钥。 */
    private static final String SECRET = "dev-shared-secret-change-me";

    /** 签名格式与内容必须和服务端逐字节一致。 */
    @Test
    @DisplayName("签名与服务端算法一致")
    void signMatchesServerAlgorithm() {
        long userId = 6L;
        String expected = userId + ":" + serverStyleHmac(String.valueOf(userId), SECRET);
        assertEquals(expected, McpCallerToken.sign(userId, SECRET));
    }

    /** 不同用户签出不同令牌，避免固定令牌被跨账号复用。 */
    @Test
    @DisplayName("不同用户签名不同")
    void differentUsersProduceDifferentTokens() {
        assertTrue(!McpCallerToken.sign(2L, SECRET).equals(McpCallerToken.sign(6L, SECRET)));
    }

    /** 密钥变化必须导致签名变化，防止密钥配置错误仍被误用。 */
    @Test
    @DisplayName("密钥不同签名不同")
    void differentSecretsProduceDifferentTokens() {
        assertTrue(!McpCallerToken.sign(6L, SECRET).equals(McpCallerToken.sign(6L, "another-secret")));
    }

    /** 仅 ltm- 前缀且显式映射的账号可签名，未映射/匿名/伪造前缀一律拒绝。 */
    @Test
    @DisplayName("forSubject 仅对已绑定账号签名")
    void forSubjectSignsOnlyBoundAccounts() {
        var props = new McpProperties(true, "t", "http://x", Duration.ofSeconds(1),
                Duration.ofSeconds(1), Map.of("demo.mcp", 6L), SECRET);
        assertEquals(McpCallerToken.sign(6, SECRET), McpCallerToken.forSubject("ltm-demo.mcp", props));
        assertEquals(null, McpCallerToken.forSubject("ltm-unknown", props));
        assertEquals(null, McpCallerToken.forSubject("demo.mcp", props));
        assertEquals(null, McpCallerToken.forSubject(null, props));
        var noSecret = new McpProperties(true, "t", "http://x", Duration.ofSeconds(1),
                Duration.ofSeconds(1), Map.of("demo.mcp", 6L), "");
        assertEquals(null, McpCallerToken.forSubject("ltm-demo.mcp", noSecret));
    }

    /** 独立实现的期望值算法（对应服务端 CallerAuth.sign），仅用于测试交叉验证。 */
    private static String serverStyleHmac(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
