package com.ai.agentlearning.agent;

import com.ai.agentlearning.config.MemoryProperties;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.VersionedState;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.function.Supplier;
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
     * <p>返回的 Flux 是<b>冷流</b>，只有被订阅才会真正发起模型调用，且 AgentScope 的状态写回
     * （{@code saveStateToSession}）发生在流终止之前、{@code AgentResultEvent} 发出之时。
     * 这意味着调用方必须把「写 turn、压缩历史」这类收尾动作挂在终止信号上，
     * 否则会在状态尚未落库时就去读它。
     *
     * <p>不要在本方法外面 {@code .block()}：流式接口的价值就在于分片可以边生成边推给客户端，
     * 阻塞会把流退化成一次性返回。
     *
     * <p>调用方必须持有该会话的分布式锁。本方法内部另有 AgentScope 的进程内
     * {@code callGates} 闸门（同会话排队），但它只在单 JVM 内有效，跨 Pod 依赖会话锁。
     *
     * @param userId    用户标识，用于隔离 AgentState 命名空间
     * @param sessionId 会话标识，同一标识的多次调用共享上下文
     * @param question  本轮用户提问
     * @return AgentScope 事件流；订阅后才会执行，终止时状态已由框架写回 stateStore
     */
    public Flux<AgentEvent> streamEvents(String userId, String sessionId, String question) {
        RuntimeContext context = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return agent.streamEvents(question, context);
    }

    /**
     * 缓存缺失或上轮未完整提交时，使用 MySQL 已完成轮次重建 AgentState。
     *
     * <p>本方法在会话锁内调用，正常路径下不会与别的写入者并发。但仍然用
     * {@code saveIfVersion} 而不是无条件 {@code save}：锁租约过期或 Redis 抖动时，
     * 另一个 Pod 可能刚好已经写入了状态，此时无条件写会把它覆盖掉。
     * 改成 CAS 后这种重叠会被拒绝并上抛，交给上层按冲突处理。
     *
     * @param userId      用户标识，用于隔离 AgentState 命名空间
     * @param sessionId   会话标识
     * @param rebuild     上一轮留下待提交标记时为 true，即使 Redis 命中也不能沿用半轮状态
     * @param loadHistory 仅在 Redis 未命中或需要重建时调用，按时间正序返回最近已完成轮次的消息
     * @throws ConcurrentSessionModificationException 恢复期间状态被其他写入者改动
     */
    public void restoreState(String userId, String sessionId, boolean rebuild,
            Supplier<List<AgentContextMessage>> loadHistory) {
        VersionedState<AgentState> cached = agentStateStore.getVersioned(
                userId, sessionId, AGENT_STATE_NAME, AgentState.class);
        if (cached.isPresent() && !rebuild) {
            // 单例 Agent 的进程内快照可能比 Redis 旧，例如上一轮由其他实例完成。
            agent.clearStateCache(userId, sessionId);
            return;
        }

        // 正常命中不查 MySQL。上轮失败、取消或进程崩溃时，才按持久化的完整轮次重建。
        List<Msg> context = loadHistory.get().stream().map(this::toAgentMessage).toList();
        AgentState restoredState = AgentState.builder()
                .userId(userId)
                .sessionId(sessionId)
                .context(context)
                .build();
        // 先清进程内快照：避免本 Pod 的 stateCache 里残留上一份旧状态，影响后续调用。
        agent.clearStateCache(userId, sessionId);
        // expected 用读取时拿到的版本号（状态不存在时为 0）。Redis 侧的 Lua 脚本会先比对
        // 当前版本再写入，因此「读不到 → 写」这个 check-then-act 窗口被收成了原子操作。
        long newVersion = agentStateStore.saveIfVersion(
                userId, sessionId, AGENT_STATE_NAME, restoredState, cached.version());
        if (newVersion == AgentStateStore.UNVERSIONED) {
            // 状态已被别的写入者创建。直接失败而不是重试：调用方（会话锁持有者）
            // 会把这一轮收口为失败并返回 409，比覆盖别人的上下文安全。
            throw new ConcurrentSessionModificationException(
                    userId, sessionId, AGENT_STATE_NAME, cached.version());
        }
        // 清除进程内快照，使后续调用从刚保存的 Redis 状态恢复。
        agent.clearStateCache(userId, sessionId);
    }

    /**
     * 回复成功后裁剪较早的完整问答轮次，并保存有长度上限的短期状态。
     *
     * <p>它控制的是 Redis 中保留给后续模型调用的短期上下文，确保 Redis 中的短期状态
     * 不会无限增长，从而避免内存溢出和性能问题。
     *
     * <p>裁剪是典型的 read-modify-write：用 {@code getVersioned} 读、用 {@code saveIfVersion}
     * 写，中间不做任何阻塞操作。正常路径在会话锁内完成；锁失效时 CAS 会拒绝写入并上抛，
     * 由调用方清除 Redis 状态、让下一轮从 MySQL 重建，而不是把别人的最新上下文裁掉。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @throws ConcurrentSessionModificationException 裁剪期间状态被其他写入者改动
     */
    public void compactHistory(String userId, String sessionId) {
        VersionedState<AgentState> versioned = agentStateStore.getVersioned(
                userId, sessionId, AGENT_STATE_NAME, AgentState.class);
        if (!versioned.isPresent()) {
            // 状态不存在（已过期或已被清除）：没有可裁剪的内容，交给下一轮的恢复逻辑处理。
            return;
        }
        AgentState state = versioned.value();
        List<Msg> context = state.contextMutable();
        int excess = context.size() - memoryProperties.maxHistoryMessages();
        if (excess <= 0) {
            return;
        }
        // 从第 excess 条消息开始向后找到第一条 USER 消息，保证裁剪边界落在「一问一答」的起点，
        // 不会把一轮问答从中间截断。
        int firstUser = excess;
        while (firstUser < context.size() && context.get(firstUser).getRole() != MsgRole.USER) {
            firstUser++;
        }
        if (firstUser <= 0 || firstUser >= context.size()) {
            return;
        }
        context.subList(0, firstUser).clear();
        long newVersion = agentStateStore.saveIfVersion(
                userId, sessionId, AGENT_STATE_NAME, state, versioned.version());
        if (newVersion == AgentStateStore.UNVERSIONED) {
            throw new ConcurrentSessionModificationException(
                    userId, sessionId, AGENT_STATE_NAME, versioned.version());
        }
        agent.clearStateCache(userId, sessionId);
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
