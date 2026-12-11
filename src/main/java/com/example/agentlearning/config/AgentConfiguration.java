package com.example.agentlearning.config;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Stage 0 的 Agent 装配：一个模型 + 一个不带工具的 ReActAgent。 */
@Configuration
public class AgentConfiguration {

    @Bean
    OpenAIChatModel chatModel(AgentProperties properties) {
        return OpenAIChatModel.builder()
                // 调用模型服务所需的 API 密钥；从配置绑定读取，避免把密钥写进代码。
                .apiKey(properties.apiKey())
                // 模型服务的 API 根地址；可以是 OpenAI，也可以是兼容 OpenAI 协议的服务商地址。
                .baseUrl(properties.baseUrl())
                // 服务商识别的模型 ID；决定本次请求具体使用哪个模型。
                .modelName(properties.model())
                // 关闭流式输出：模型生成完整回答后才返回一个结果。
                // 因此当前 HTTP 接口会等模型生成结束，再一次性把回答返回给前端；
                // 若设为 true，模型会分片返回，还需要把 Controller 改造成 SSE 等流式接口。
                .stream(true)//false为非流式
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

    @Bean
    ReActAgent agent(OpenAIChatModel chatModel) {
        return ReActAgent.builder()
                .name("learning-agent")
                .sysPrompt("你是一个简洁、准确的问答助手。")
                .model(chatModel)
                .build();
    }

}
