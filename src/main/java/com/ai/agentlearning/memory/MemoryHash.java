package com.ai.agentlearning.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 长期记忆用到的 SHA-256 摘要工具。
 *
 * <p>本分支不实现身份认证（单用户演示，userId 固定），因此这里只保留纯哈希能力，
 * 服务于两个与身份无关的场景：
 * <ol>
 *   <li>非结构化记忆（episode）的去重键：{@code hash(userId + "|" + 去掉空白的正文)}，
 *       避免同一条历史经历被重复写入；</li>
 *   <li>ES 向量索引的 owner 字段：用哈希而非明文 userId 存租户标识，
 *       避免把可读的用户标识泄漏到外部检索系统。</li>
 * </ol>
 */
public final class MemoryHash {

    private MemoryHash() {
    }

    /**
     * 计算文本的 SHA-256 十六进制摘要。
     *
     * @param text 待摘要文本
     * @return 64 位小写十六进制字符串
     * @throws IllegalStateException 运行环境不支持 SHA-256（标准 JDK 不会发生）
     */
    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
