package com.ai.agentlearning.config;

import com.ai.agentlearning.memory.MemoryTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import com.ai.agentlearning.token.TokenBudgetMiddleware;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Agent 装配配置：创建模型客户端和带候选记忆工具的 ReActAgent。 */
@Configuration
public class AgentConfiguration {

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

    /**
     * 创建并暴露全局唯一的工具注册表 Bean。
     *
     * <p>原先 Toolkit 是 {@link #agent(...)} 方法内的局部变量，导致其它配置类无法拿到它注册工具。
     * 提升为 Bean 后，本地工具（{@link MemoryTools}）在此注册，MCP 工具由
     * {@link McpClientConfig} 注入同一个实例后注册——两者最终汇入同一张工具表，对模型透明。
     * Toolkit 是线程安全的可变注册表（SDK 内部用并发容器），单例共享符合其设计。
     *
     * @return 已注册本地工具的 Toolkit 单例
     */
    @Bean
    Toolkit toolkit() {
        var toolkit = new Toolkit();
        toolkit.registerTool(new MemoryTools());
        return toolkit;
    }

    /**
     * 创建 ReAct 推理引擎并接入按会话持久化的状态存储。
     * 引擎由请求共享；每次调用通过 RuntimeContext 选择对应的对话状态。
     */
    @Bean
    ReActAgent agent(OpenAIChatModel chatModel, AgentStateStore agentStateStore,
            TokenBudgetMiddleware tokenBudgetMiddleware, Toolkit toolkit,
            McpClientConfig mcpClientConfig) {
        // 注入 mcpClientConfig 是为了制造 Bean 依赖：它的 @PostConstruct 会先把 MCP 工具
        // 注册进 toolkit，之后才构造 ReActAgent。ReActAgent 构造时快照工具集，若顺序反了，
        // MCP 工具就会晚于快照、永远不进入推理（实测请求只带 memory_save）。
        return ReActAgent.builder().toolkit(toolkit).maxIters(5)
                .name("learning-agent")
                .sysPrompt("你是一个简洁、准确的问答助手。")
                .model(chatModel)
                // ReActAgent 按 RuntimeContext 的 userId + sessionId 读取和保存跨轮状态。
                // 这个agentStateStore实际对应MemoryConfiguration类中的TtlAgentStateStore对象
                //agentStateStore 是 Spring 注入的——容器启动时把 MemoryConfiguration 造好的那个 bean 塞进来
                .stateStore(agentStateStore)//只要 ReActAgent 配置了 AgentStateStore，每次调用都传入正确的 userId 和 sessionId，AgentScope 就会自动读取该会话的历史消息，并与本轮用户提问、系统提示词等组合成模型输入，再发送给大模型，并在调用后保存更新后的状态。应用代码不需要手动拼接历史消息。
                // 显式指定冲突策略为 FAIL。builder 不设置时默认取 OVERWRITE：CAS 冲突后仍会读回最新版本
                // 无条件写回，只打一条 warn 日志——这正是「状态互相覆盖」的静默数据损坏。
                // FAIL 让冲突以 ConcurrentSessionModificationException 形式暴露出来，由
                // ApiExceptionHandler 转成 HTTP 409，交给调用方决定是否重试。
                // 选用 FAIL 而非 APPEND_MERGE：合并策略一旦有 bug，产生的脏上下文会污染
                // 后续所有轮次且难以排查；快速失败比静默合并更符合工业级做法。
                .conflictPolicy(ConflictPolicy.FAIL)
                // 挂载输入 token 预算准入：AgentScope 在调用模型前组装好完整输入后回调 onReasoning，
                // 中间件在其中精确计数，超限则 fail-closed 拒绝调用（见 TokenBudgetMiddleware）。
                // 这是短期记忆"按消息数裁剪"之外、覆盖 system/本轮问题/工具定义的最后一道防线。
                .middleware(tokenBudgetMiddleware)
                .build();
    }
}
