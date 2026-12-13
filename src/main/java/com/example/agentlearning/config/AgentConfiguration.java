package com.example.agentlearning.config;

import com.example.agentlearning.memory.ContextRecoveryMiddleware;
import com.example.agentlearning.memory.GuardedCompactionMiddleware;
import com.example.agentlearning.memory.InputTokenBudgetMiddleware;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Agent 装配：一个模型 + 一个挂了短期记忆中间件链的 ReActAgent。
 *
 * <p>中间件按 SDK 语义执行（order 越大越先执行）：
 * 冷启动恢复(5) → 收益守卫压缩(4) → 输入 token 准入(0)。
 * 会话状态由 {@link RedisAgentStateStore} 持久化——摘要消息与最近几轮原文同处一个 Redis key。
 */
@Configuration
public class AgentConfiguration {

    /**
     * 模型 Bean：兼容 OpenAI 协议的聊天模型，流式输出供 SSE 接口使用。
     */
    @Bean
    OpenAIChatModel chatModel(AgentProperties properties) {
        return OpenAIChatModel.builder()
                .apiKey(properties.apiKey())
                .baseUrl(properties.baseUrl())
                .modelName(properties.model())
                .stream(true)
                .generateOptions(GenerateOptions.builder()
                        .maxCompletionTokens(properties.maxCompletionTokens())
                        .build())
                .build();
    }

    /**
     * Agent Bean：挂上 Redis 状态存储与短期记忆中间件链。
     *
     * <p>stateStore 决定会话状态（上下文 + 摘要）存到哪里；middleware 决定每轮推理前
     * 如何恢复、压缩与准入。三个中间件作为方法参数注入（而非配置类字段），避免配置类与
     * 中间件之间形成 Bean 循环依赖。注册顺序与执行顺序解耦，SDK 按各自 order 排序。
     */
    @Bean
    ReActAgent agent(OpenAIChatModel chatModel, AgentStateStore agentStateStore,
            ContextRecoveryMiddleware contextRecovery, GuardedCompactionMiddleware guardedCompaction,
            InputTokenBudgetMiddleware inputTokenBudget) {
        return ReActAgent.builder()
                .name("learning-agent")
                .sysPrompt("你是一个简洁、准确的问答助手。")
                .model(chatModel)
                // 会话状态落 Redis：摘要消息与最近原文同一个 key。
                .stateStore(agentStateStore)
                // 短期记忆中间件链（执行序：恢复 5 → 压缩守卫 4 → token 准入 0）。
                .middleware(contextRecovery)
                .middleware(guardedCompaction)
                .middleware(inputTokenBudget)
                .build();
    }
}
