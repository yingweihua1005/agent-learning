package com.ai.agentlearning.config;

import com.ai.agentlearning.memory.ContextRecoveryMiddleware;
import com.ai.agentlearning.memory.GuardedCompactionMiddleware;
import com.ai.agentlearning.memory.LongTermMemoryMiddleware;
import com.ai.agentlearning.memory.MemoryTools;
import com.ai.agentlearning.memory.MemoryPolicy;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import com.ai.agentlearning.token.InputTokenBudgetMiddleware;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Agent 装配：一个模型 + 一个挂了记忆中间件链的 ReActAgent。
 *
 * <p>中间件按 SDK 语义执行（order 越大越先执行）：
 * 冷启动恢复(5) → 收益守卫压缩(4) → 长期记忆注入(2) → 输入 token 准入(0)。
 * 会话状态由 {@link RedisAgentStateStore} 持久化——摘要消息与最近几轮原文同处一个 Redis key；
 * 长期记忆则落在 MySQL，由注入中间件每轮按预算临时注入，不写回 Redis。
 */
@Configuration
@EnableConfigurationProperties(MemoryPolicy.class)
public class AgentConfiguration {

    /**
     * 模型 Bean：兼容 OpenAI 协议的聊天模型，流式输出供 SSE 接口使用。
     *
     * @param properties 模型端点与生成参数配置
     * @return 流式 OpenAI 兼容模型客户端
     */
    @Bean
    OpenAIChatModel chatModel(AgentProperties properties) {
        return OpenAIChatModel.builder()
                // 调用模型服务所需的 API 密钥；从配置绑定读取，避免把密钥写进代码。
                .apiKey(properties.apiKey())
                // 模型服务的 API 根地址；可以是 OpenAI，也可以是兼容 OpenAI 协议的服务商地址。
                .baseUrl(properties.baseUrl())
                // 服务商识别的模型 ID；决定本次请求具体使用哪个模型。
                .modelName(properties.model())
                // 开启流式输出：模型边生成边返回分片，AgentScope 把分片转成事件流，
                // 再由业务层翻译成 SSE 的 delta 事件推给前端。
                .stream(true)
                // 限制模型本次「生成内容」的最大 token 数，不是输入上下文长度。
                .generateOptions(GenerateOptions.builder()
                        .maxCompletionTokens(properties.maxCompletionTokens())
                        .build())
                .build();
    }

    /**
     * Agent Bean：挂上 Redis 状态存储、记忆工具与中间件链。
     *
     * <p>stateStore 决定会话状态（上下文 + 摘要）存到哪里；middleware 决定每轮推理前
     * 如何恢复、压缩、注入与准入。四个中间件作为方法参数注入（而非配置类字段），避免配置类与
     * 中间件之间形成 Bean 循环依赖。注册顺序与执行顺序解耦，SDK 按各自 order 排序。
     *
     * <p>{@code maxIters(5)} 是 ReAct 循环上限：模型每轮最多「推理 → 调工具 → 再推理」5 次，
     * 防止工具调用失败时无限重试。
     *
     * @param chatModel          模型客户端
     * @param agentStateStore    会话状态存储（Redis）
     * @param contextRecovery    冷启动恢复中间件（order=5）
     * @param guardedCompaction  压缩守卫中间件（order=4）
     * @param longTermMemory     长期记忆注入中间件（order=2）
     * @param inputTokenBudget   输入 token 准入中间件（order=0）
     * @return 挂好中间件链与记忆工具的 ReActAgent
     */
    @Bean
    ReActAgent agent(OpenAIChatModel chatModel, AgentStateStore agentStateStore,
            ContextRecoveryMiddleware contextRecovery, GuardedCompactionMiddleware guardedCompaction,
            LongTermMemoryMiddleware longTermMemory, InputTokenBudgetMiddleware inputTokenBudget,
            MemoryPolicy policy) {
        // 记忆工具：模型发现用户稳定信息时主动调用 memory_save 提交候选。
        // 工具只写本轮内存态（MemoryRun.pending），真正落库由成功轮次复核后执行。
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new MemoryTools(policy));
        return ReActAgent.builder()
                .name("learning-agent")
                .sysPrompt("你是一个简洁、准确的问答助手。")
                .model(chatModel)
                .toolkit(toolkit)
                .maxIters(5)
                // 会话状态落 Redis：摘要消息与最近原文同一个 key。
                .stateStore(agentStateStore)
                // 记忆中间件链（业务中间件执行序：恢复 5 → 压缩守卫 4 → 长期记忆注入 2 → token 准入 0；
                // SDK 还会在这批之前前置一个 GracefulShutdownMiddleware(1)，详见 ContextRecoveryMiddleware 的 order() 说明）。
                .middleware(contextRecovery)//恢复的是会话上下文。从 MySQL turn 表里已完成的问答轮次，重建 Redis 里丢失的 AgentState.context（也就是模型下一轮要看到的历史消息）。恢复的数据只做裁剪（丢旧轮），不做压缩（压成摘要）
                .middleware(guardedCompaction)// 会话内压缩守卫中间件。压缩的是会话摘要。如果会话摘要太长，就压缩会话摘要，把旧轮次的摘要删除。
                .middleware(longTermMemory)// 长期记忆注入：把召回的画像偏好与历史经历按预算前置进本次输入，不写回 Redis。
                .middleware(inputTokenBudget)// 在模型推理前对完整输入做 token 准入,输入 token 准入中间件。如果用户输入太长，就拒绝服务。
                .build();
    }
}
