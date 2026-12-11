package com.ai.agentlearning.agent;

import com.ai.agentlearning.config.MemoryProperties;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 封装 AgentScope 调用及短期 AgentState 的恢复、裁剪和清理。 */
@Component
public class AgentRuntime {

    /** AgentScope ReActAgent 单例；会话状态由 RuntimeContext 中的用户和会话标识隔离。 */
    @Resource
    private ReActAgent agent;

    /** 持久化 AgentState 的 Redis 存储。 */
    @Resource
    private AgentStateStore agentStateStore;

    /** 短期记忆上下文长度配置。 */
    @Resource
    private MemoryProperties memoryProperties;

    /** AgentScope 主运行状态快照使用的标准键名。 */
    private static final String AGENT_STATE_NAME = "agent_state";

    /**
     * 以流式方式调用 Agent，返回 AgentScope 的原始事件流。
     *
     * <p>与 {@link #call} 的关键差异：本方法返回的 Flux 是**冷流**，只有被订阅才会真正发起
     * 模型调用，且 AgentScope 的状态写回（{@code saveStateToSession}）发生在流的终止信号
     * 之后。这意味着调用方必须把「写 turn、压缩历史」这类收尾动作挂在终止信号上，
     * 否则会在状态尚未落库时就去读它。
     *
     * <p>不要在本方法外面 {@code .block()}：流式接口的价值就在于分片可以边生成边推给客户端，
     * 阻塞会把流退化成一次性返回。
     *
     * @param userId   用户标识，用于隔离 AgentState 命名空间
     * @param sessionId 会话标识，同一标识的多次调用共享上下文
     * @param question 本轮用户提问
     * @return AgentScope 事件流；订阅后才会执行，终止时状态已由框架写回 stateStore
     */
    public Flux<AgentEvent> streamEvents(String userId, String sessionId, String question) {
        RuntimeContext context = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        // streamEvents 与 call 走同一个 callGates 串行化闸门（ReActAgent.callSerializationKey
        // 返回 slotKey(userId, sessionId)），因此同会话的流式与非流式调用在单实例内会被排队，
        // 不会交错读写同一份 AgentState。
        return agent.streamEvents(question, context);
    }

    /** Redis 中没有短期状态时，使用数据库读取的完整轮次恢复 AgentState。 */
    public void restoreStateIfMissing(String userId, String sessionId, List<AgentContextMessage> messages) {
        Optional<AgentState> cachedState = agentStateStore.get(
                userId, sessionId, AGENT_STATE_NAME, AgentState.class);
        if (cachedState.isPresent()) {
            return;
        }

        List<Msg> context = messages.stream().map(this::toAgentMessage).toList();
        AgentState restoredState = AgentState.builder()
                .userId(userId)
                .sessionId(sessionId)
                .context(context)
                .build();
        agent.clearStateCache(userId, sessionId);
        agentStateStore.save(userId, sessionId, AGENT_STATE_NAME, restoredState);
        // 清除进程内快照，使后续调用从刚保存的 Redis 状态恢复。
        agent.clearStateCache(userId, sessionId);
    }

    /** 回复成功后裁剪较早的完整问答轮次，并保存有长度上限的短期状态。
     * 执行了 20 条消息的裁剪：每轮成功后检查 Redis 中的 AgentState，超出上限就删除较早的完整问答轮次，并把裁剪后的状态保存回 Redis。
     *
     * 它控制的是 Redis 中保留给后续模型调用的短期上下文
     * 它确保了 Redis 中的短期状态不会无限增长，从而避免了内存溢出和性能问题。
     * */
    public void compactHistory(String userId, String sessionId) {
        agentStateStore.get(userId, sessionId, AGENT_STATE_NAME, AgentState.class)
                .ifPresent(state -> {
                    List<Msg> context = state.contextMutable();
                    int excess = context.size() - memoryProperties.maxHistoryMessages();
                    if (excess <= 0) {
                        return;
                    }
                    int firstUser = excess;
                    while (firstUser < context.size() && context.get(firstUser).getRole() != MsgRole.USER) {
                        firstUser++;
                    }
                    if (firstUser > 0 && firstUser < context.size()) {
                        context.subList(0, firstUser).clear();
                        agentStateStore.save(userId, sessionId, AGENT_STATE_NAME, state);
                        agent.clearStateCache(userId, sessionId);
                    }
                });
    }

    /** 同时删除 AgentScope 进程内快照和 Redis 中对应的会话状态。 */
    public void clearState(String userId, String sessionId) {
        agent.clearStateCache(userId, sessionId);
        agentStateStore.delete(userId, sessionId);
    }

    /** 将持久化角色名称转换为 AgentScope 的消息对象。 */
    private Msg toAgentMessage(AgentContextMessage message) {
        MsgRole role = "USER".equals(message.role()) ? MsgRole.USER : MsgRole.ASSISTANT;
        return Msg.builder().role(role).textContent(message.content()).build();
    }
}
