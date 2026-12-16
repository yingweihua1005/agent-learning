package com.ai.agentlearning.config;

import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 签发 MCP Server 要求的调用方身份令牌 {@code callerToken}。
 *
 * <p>算法必须与 mcp-test-server 的 {@code CallerAuth.sign} 完全一致：
 * {@code userId + ":" + hex(HMAC-SHA256(String.valueOf(userId), secret))}。
 * 任何一处字符（大小写、分隔符、编码）不一致都会被服务端拒签，因此这里逐字节对齐其实现。
 *
 * <p>分享简化：本演示在启动时按固定 {@code demoUserId} 签发一次并作为 preset 注入，
 * 不代表多用户生产形态。生产应按当前登录用户逐请求签发（见分享文档"下一步演进"）。
 */
public final class McpCallerToken {

    /** 工具类不可实例化。 */
    private McpCallerToken() {
    }

    /**
     * 按给定的用户 ID 与共享密钥签发令牌。
     *
     * @param userId 演示用户 ID，直接参与 HMAC 数据
     * @param secret 与 MCP Server 端一致的共享密钥
     * @return 形如 {@code 6:ab12...} 的令牌
     */
    public static String sign(long userId, String secret) {
        return userId + ":" + hmac(String.valueOf(userId), secret);
    }

    /**
     * 计算 HMAC-SHA256 并转成小写十六进制字符串。
     *
     * <p>这里用 {@link Character#forDigit} 逐字节转 hex，与服务端实现保持同样的字节序和输出格式；
     * 不用 {@code HexFormat} 是为了避免 JDK 版本差异带来的实现分歧。
     *
     * @param data   待签名数据
     * @param secret 共享密钥
     * @return 64 位小写十六进制摘要
     */
    private static String hmac(String data, String secret) {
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
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }
}
