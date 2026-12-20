package com.ai.agentlearning.config;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 主子 Agent 共享模型客户端。业务角色、工具和上下文分别装配。 */
@Configuration
public class AgentConfiguration {

    /**
     * 主子助手在启动阶段共用一份经过全局排除和身份包装的目录。
     * 目录只用于查找工具，不整体交给模型。各助手仍然分别构造自己的 Toolkit。
     */
    @Bean
    Toolkit mcpCatalog(McpToolRegistrar registrar, McpProperties settings) {
        var catalog = new Toolkit();
        registrar.register(catalog, settings.excludeTools());
        return catalog;
    }

    /** 创建可复用的流式 OpenAI 兼容模型客户端。 */
    @Bean
    OpenAIChatModel chatModel(AgentProperties properties) {
        return OpenAIChatModel.builder()
                // 调用模型服务所需的 API 密钥；从配置绑定读取，避免把密钥写进代码。
                .apiKey(properties.apiKey())
                // 模型服务的 API 根地址；可以是 OpenAI，也可以是兼容 OpenAI 协议的服务商地址。
                .baseUrl(properties.baseUrl())
                // 服务商识别的模型 ID；决定本次请求具体使用哪个模型。
                .modelName(properties.model())
                // 开启流式输出：模型边生成边返回分片，AgentScope 再把分片转成事件流，
                // 由 ConversationServiceImpl 翻译成 SSE 的 delta 事件推给前端。
                // 全工程只有流式一条问答链路，不需要再保留非流式模型 Bean。
                .stream(true)
                // GenerateOptions 是“本次模型生成请求”的参数集合，用来控制模型如何生成回答，
                // 例如最大输出 token 数、温度等采样参数。这里用 builder 逐项设置；当前只显式
                // 设置最大输出 token 数，未设置的选项由 AgentScope / 模型服务使用各自默认值。
                .generateOptions(GenerateOptions.builder()
                        // 限制模型本次“生成内容”的最大 token 数，不是字符数，也不是输入上下文长度。
                        // 上限太小会让回答变短或被截断；某些带推理过程的模型还会把推理 token
                        // 计入生成预算，因此可见回答可能比预期更短。上限越大，模型最多可生成的内容越多。
                        .maxCompletionTokens(properties.maxCompletionTokens())
                        .build())
                .build();
    }

}
