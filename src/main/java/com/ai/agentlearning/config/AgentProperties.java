package com.ai.agentlearning.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 保存从 {@code agent.model} 配置项绑定的模型端点和生成参数。 */
@ConfigurationProperties("agent.model")
public record AgentProperties(
        /** 调用模型服务时使用的 API 密钥。 */
        String apiKey,
        /** OpenAI 兼容模型服务的 API 根地址。 */
        String baseUrl,
        /** 模型服务商识别的模型 ID。 */
        String model,
        /** 单次模型回复允许使用的最大生成 Token 数。 */
        int maxCompletionTokens) {
}
