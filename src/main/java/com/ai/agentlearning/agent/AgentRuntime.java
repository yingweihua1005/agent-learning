package com.ai.agentlearning.agent;

import com.ai.agentlearning.memory.MemoryRun;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * Agent 调用入口：把 AgentScope 的 Agent 实例与运行时上下文装配细节收在本层。
 *
 * <p><b>为什么需要这一层</b>：业务服务只应表达「以某用户身份、某会话发起一轮提问」，
 * 不应直接持有 {@link ReActAgent}、也不应自己拼 {@link RuntimeContext}。
 * 短期记忆的读写（冷启动恢复、压缩写回）全部由挂在 Agent 上的中间件完成，
 * 它们通过 {@code RuntimeContext} 里的 userId + sessionId 定位同一份 AgentState，
 * 因此这里必须保证「每一轮都用同一套身份标识」，否则中间件读到的就不是同一份状态。
 *
 * <p><b>长期记忆的传递方式</b>：{@link MemoryRun} 是仅本轮可见的运行时对象，
 * 通过 {@code RuntimeContext} 传给中间件与工具——工具从 context 取它来提交候选，
 * 中间件从 context 取它来注入历史事实。这样做而不是让中间件各自去查库，
 * 是为了让「本轮看到的记忆快照」在整条链路上保持一致。
 */
@Component
public class AgentRuntime {

    /** AgentScope ReActAgent 单例；会话状态由 RuntimeContext 中的用户和会话标识隔离。 */
    @Resource
    private ReActAgent agent;

    /**
     * 以流式方式发起一轮提问，返回 AgentScope 的原始事件流。
     *
     * <p>返回的 Flux 是<b>冷流</b>：只有被订阅才会真正发起模型调用。
     * 状态写回（{@code saveStateToSession}）发生在流终止之前、{@code AgentResultEvent} 发出之时，
     * 因此调用方必须把「落库轮次」这类收尾动作挂在最终结果事件上，
     * 否则会在状态尚未写回时就去读它。
     *
     * @param userId    用户标识，用于隔离 AgentState 命名空间（Redis 键的 userId 段）
     * @param sessionId 会话标识，同一标识的多次调用共享短期上下文
     * @param question  本轮用户提问
     * @param run       本轮长期记忆运行时上下文；为 null 表示本轮不启用长期记忆
     * @return AgentScope 事件流；订阅后才会执行
     */
    public Flux<AgentEvent> streamEvents(String userId, String sessionId, String question, MemoryRun run) {
        // userId 与 sessionId 共同决定 Redis 键空间；中间件链（恢复 → 压缩 → 准入）
        // 正是靠这两个值定位同一份 AgentState，缺一不可。
        RuntimeContext context = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        if (run != null) {
            // 长期记忆的运行时对象：工具（MemoryTools）与注入中间件都从 context 取它。
            context.put(MemoryRun.KEY, run);
        }
        return agent.streamEvents(question, context);
    }
}
