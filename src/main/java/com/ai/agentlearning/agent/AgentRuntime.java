package com.ai.agentlearning.agent;

import com.ai.agentlearning.observability.TurnTrace;
import com.ai.agentlearning.agent.orchestration.AgentCallBudget;
import com.ai.agentlearning.agent.orchestration.ManagerProperties;
import com.ai.agentlearning.knowledge.KnowledgeFallback;
import com.ai.agentlearning.knowledge.KnowledgeRecall;
import com.ai.agentlearning.memory.MemoryRecall;
import com.ai.agentlearning.memory.MemoryRun;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.token.TokenBudgetMiddleware;
import com.ai.agentlearning.token.TokenCounter;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.VersionedState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 封装 AgentScope 调用及短期 AgentState 的恢复、裁剪和清理。 */
@Component
public class AgentRuntime {

    private static final Logger LOGGER = LoggerFactory.getLogger(AgentRuntime.class);

    /** AgentScope ReActAgent 单例；会话状态由 RuntimeContext 中的用户和会话标识隔离。 */
    @Resource
    private ReActAgent agent;

    @Resource private MemoryRecall memoryRecall;
    @Resource private KnowledgeRecall knowledgeRecall;
    @Resource private ManagerProperties manager;

    /** 持久化 AgentState 的 Redis 存储。 */
    @Resource
    private OwnedStateStore agentStateStore;

    /** 短期记忆上下文长度配置。 */
    @Resource
    private MemoryProperties memoryProperties;

    /** 输入 token 预算配置（裁剪目标与准入上限）。 */
    @Resource
    private TokenBudgetProperties tokenBudgetProperties;

    /** token 计量器，用于按 token 裁剪历史。 */
    @Resource
    private TokenCounter tokenCounter;

    /** 指标注册表；裁剪的成功与放弃都需要可观测，否则线上只能靠翻日志。 */
    @Resource
    private MeterRegistry meterRegistry;

    /** 成功裁剪计数：丢弃了至少一条历史消息。 */
    private Counter trimmedCounter;
    /** 放弃裁剪计数（原因：token 预算不可满足，即最近一轮自身就超预算）。 */
    private Counter skippedTokenCounter;
    /** 放弃裁剪计数（原因：上下文里找不到可用的 USER 裁剪边界，属于上下文畸形）。 */
    private Counter skippedBoundaryCounter;

    /**
     * 依赖注入完成后注册裁剪相关的 Counter。
     *
     * <p>放在 {@code @PostConstruct} 而不是字段声明处：counter 的注册依赖注入进来的
     * {@code meterRegistry}，字段注入的赋值发生在本方法之前，这里可以安全使用。
     * 写法与 {@code RedisLockService.init()} 保持一致。
     */
    @PostConstruct
    public void init() {
        // 三种结果用同一个指标名 + result 标签区分，便于在监控里一次拉全。
        this.trimmedCounter = Counter.builder("agent.memory.compaction")
                .tag("result", "trimmed").register(meterRegistry);
        this.skippedTokenCounter = Counter.builder("agent.memory.compaction")
                .tag("result", "skipped_token_unsatisfiable").register(meterRegistry);
        this.skippedBoundaryCounter = Counter.builder("agent.memory.compaction")
                .tag("result", "skipped_no_user_boundary").register(meterRegistry);
    }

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
     * @param summary   已持久化的较早对话摘要，仅注入本次推理输入
     * @return AgentScope 事件流；订阅后才会执行，终止时状态已由框架写回 stateStore
     */
    public Flux<AgentEvent> streamEvents(String userId, String sessionId, String question, String summary, MemoryRun run) {
        RuntimeContext context = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        if (summary != null) {
            context.put(TokenBudgetMiddleware.CONVERSATION_SUMMARY, summary);
        }
        context.put(TurnTrace.Node.class, run.diagnostic);
        memoryRecall.prepare(run);
        context.put(MemoryRun.KEY, run);
        // 每轮创建一次。两个并行委派共享配额，用户下一轮提问重新计数。
        context.put(AgentCallBudget.KEY, manager.newBudget());
        // 由平台的真实轮次关联 MCP 日志，不接受模型传入的追踪标识。
        if (run.turn != null) context.put("turnId", run.turn);
        // 两层仅在本轮主上下文共享知识。前置命中后再启动 ReAct，混合任务即使知识不可用也继续查询。
        return knowledgeRecall.prepare(context, question).flatMapMany(knowledge -> {
            if (knowledge.shouldFallback()) return Flux.just(new KnowledgeFallback(knowledge.prefetch()));
            var main = run.diagnostic.child("AGENT",agent.getName());
            context.put(TurnTrace.Node.class,main);
            return Flux.defer(() -> agent.streamEvents(question, context))
                    .doOnNext(event -> {
                        if (event instanceof io.agentscope.core.event.AgentResultEvent) main.end("SUCCESS");
                    }).doOnError(main::error).doFinally(main::terminal);
        });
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
            Supplier<List<AgentContextMessage>> loadHistory, SessionLock lock, TurnTrace.Node node) {
        VersionedState<AgentState> cached = agentStateStore.getVersioned(
                userId, sessionId, AGENT_STATE_NAME, AgentState.class);
        node.attr("redisHit",cached.isPresent()).attr("source",cached.isPresent() && !rebuild ? "REDIS" : "MYSQL");
        if (cached.isPresent() && !rebuild) {
            // 单例 Agent 的进程内快照可能比 Redis 旧，例如上一轮由其他实例完成。
            agent.clearStateCache(userId, sessionId);
            return;
        }

        // 正常命中不查 MySQL。上轮失败、取消或进程崩溃时，才按持久化的完整轮次重建。
        List<Msg> context = loadHistory.get().stream().map(this::toAgentMessage).toList();
        node.attr("messages",context.size());
        AgentState restoredState = AgentState.builder()
                .userId(userId)
                .sessionId(sessionId)
                .context(context)
                .build();
        // 先清进程内快照：避免本 Pod 的 stateCache 里残留上一份旧状态，影响后续调用。
        agent.clearStateCache(userId, sessionId);
        // expected 用读取时拿到的版本号（状态不存在时为 0）。Redis 侧的 Lua 脚本会先比对
        // 当前版本再写入，因此「读不到 → 写」这个 check-then-act 窗口被收成了原子操作。
        long newVersion = agentStateStore.saveOwned(
                userId, sessionId, AGENT_STATE_NAME, restoredState, cached.version(), lock);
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
     * 裁剪较早的完整问答轮次，并保存受"消息数 + token"双重上限约束的短期状态。
     *
     * <p><b>调用时机有两处</b>，缺一不可：
     * <ol>
     *   <li><b>每轮调用模型之前</b>（{@code restoreState} 之后）：rebuild 分支按消息条数从 MySQL
     *       重建，不受 token 预算约束；不裁剪就会把一份超预算状态写进 Redis 并被标记为可复用，
     *       下一轮必然被准入拒绝。同时这一处也让「配置调小 max-history-tokens」能自愈。</li>
     *   <li><b>每轮提交成功之后</b>：把本轮新增的问答也纳入约束，防止状态无限增长。</li>
     * </ol>
     * 两处都在同一把会话锁内执行。
     *
     * <p>它控制的是 Redis 中保留给后续模型调用的短期上下文，确保短期状态不会无限增长。
     * 裁剪由两个上限共同决定，取更严格者：
     * <ul>
     *   <li>{@code maxHistoryMessages}：消息条数上限，防止条数过多导致轮次元数据膨胀；</li>
     *   <li>{@code maxHistoryTokens}：token 上限，防止"条数少但每条极长"撑爆输入预算
     *       （这正是纯消息数裁剪的盲区）。</li>
     * </ul>
     * 任一上限未超都不裁剪；两个都超时，按更大刀的那个起点裁剪。
     *
     * <p><b>边界必须落在问答起点</b>：裁剪点取"待丢弃区间之后的第一条 USER 消息"，
     * 保证不会把一轮问答从中间截断，留下没有提问的孤立回答或反之。
     *
     * <p>裁剪是典型的 read-modify-write：用 {@code getVersioned} 读、用 {@code saveIfVersion}
     * 写，中间不做任何阻塞操作。正常路径在会话锁内完成；锁失效时 CAS 会拒绝写入并上抛，
     * 调用方保留待提交标记，下一轮从 MySQL 重建。
     *
     * <p><b>放弃裁剪必须可观测</b>：放弃时分别按「token 预算不可满足」与「缺少 USER 边界」
     * 打 WARN 并递增 {@code agent.memory.compaction} 计数（{@code result} 标签区分）。
     * 两种原因处置方式不同——前者属预期、应调配置，后者属状态畸形、需要排查——
     * 因此不能合并成一个指标，也不能静默。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @throws ConcurrentSessionModificationException 裁剪期间状态被其他写入者改动
     */
    public void compactHistory(String userId, String sessionId, SessionLock lock) {
        compactHistory(userId,sessionId,lock,TurnTrace.OFF);
    }

    public void compactHistory(String userId, String sessionId, SessionLock lock, TurnTrace.Node parent) {
        var node = parent.child("MEMORY_COMPACT","裁剪近期对话");
        try {
            compact(userId,sessionId,lock,node);
            node.end("SUCCESS");
        } catch (RuntimeException error) {
            node.error(error);
            throw error;
        }
    }

    private void compact(String userId, String sessionId, SessionLock lock, TurnTrace.Node node) {
        VersionedState<AgentState> versioned = agentStateStore.getVersioned(
                userId, sessionId, AGENT_STATE_NAME, AgentState.class);
        if (!versioned.isPresent()) {
            node.attr("reason","MISSING").end("SKIPPED");
            // 状态不存在（已过期或已被清除）：没有可裁剪的内容，交给下一轮的恢复逻辑处理。
            return;
        }
        AgentState state = versioned.value();
        List<Msg> context = state.contextMutable();

        // 上限一：消息条数。超出的条数记为需要丢弃的消息数。
        node.attr("before",context.size()).attr("after",context.size());
        int excessByCount = Math.max(0, context.size() - memoryProperties.maxHistoryMessages());
        // 上限二：token。预算关闭时按 0 处理，等价于只保留消息数约束，便于灰度对照。
        int excessByTokens = 0;
        if (tokenBudgetProperties.enabled()) {
            excessByTokens = messagesToDropForTokenBudget(context, tokenBudgetProperties.maxHistoryTokens());
        }
        // 两个约束取更严格者（丢弃更多消息的那个）。都没超则直接返回。
        int toDrop = Math.max(excessByCount, excessByTokens);
        node.attr("overCount",excessByCount).attr("overBudget",excessByTokens);
        if (toDrop <= 0) {
            return;
        }

        // 从第 toDrop 条之后找到第一条 USER 消息作为新起点，保证裁剪落在问答边界。
        // 若一路找不到（几乎不可能，除非状态被破坏），放弃裁剪而不是留下畸形上下文。
        boolean dropAll = excessByTokens >= context.size() && isCompleteHistory(context);
        int newStart = dropAll ? context.size() : firstUserAtOrAfter(context, toDrop);
        if (!dropAll && (newStart <= 0 || newStart >= context.size())) {
            node.attr("reason","NO_SAFE_BOUNDARY").end("DEGRADED");
            // 放弃裁剪不能静默：一旦静默，用户只会看到「每轮都被准入拒绝」而运维侧零信号。
            // 两种放弃原因必须分开计数与告警，处置方式完全不同，不能混成一个指标。
            if (toDrop >= context.size()) {
                // token 预算不可满足：所有 USER 起点都放不下，说明最近一轮自身就超预算。
                // 此时上下文也不是完整问答，保留原快照供故障诊断，由最终输入准入处理。
                skippedTokenCounter.increment();
                LOGGER.warn("历史 token 预算不可满足，放弃裁剪，userId={}, sessionId={}, messages={}, tokens={}, "
                                + "maxHistoryTokens={}, excessByCount={}, excessByTokens={}",
                        userId, sessionId, context.size(), tokenCounter.countMessages(context),
                        tokenBudgetProperties.maxHistoryTokens(), excessByCount, excessByTokens);
            } else {
                // 找不到 USER 起点：上下文里没有可用的问答边界，属于状态畸形，需要告警排查。
                skippedBoundaryCounter.increment();
                LOGGER.warn("上下文缺少可用的 USER 裁剪边界，放弃裁剪，userId={}, sessionId={}, messages={}, "
                                + "toDrop={}, excessByCount={}, excessByTokens={}",
                        userId, sessionId, context.size(), toDrop, excessByCount, excessByTokens);
            }
            return;
        }
        context.subList(0, newStart).clear();
        long newVersion = agentStateStore.saveOwned(
                userId, sessionId, AGENT_STATE_NAME, state, versioned.version(), lock);
        if (newVersion == AgentStateStore.UNVERSIONED) {
            throw new ConcurrentSessionModificationException(
                    userId, sessionId, AGENT_STATE_NAME, versioned.version());
        }
        agent.clearStateCache(userId, sessionId);
        // 只有真正写回成功才计数：CAS 失败会抛异常，不会走到这里。
        node.attr("after",context.size()).attr("removed",newStart);
        trimmedCounter.increment();
        LOGGER.debug("短期记忆裁剪完成，userId={}, sessionId={}, dropped={}, remaining={}",
                userId, sessionId, newStart, context.size());
    }

    /**
     * 计算为把历史 token 压到预算内，需要从头部丢弃多少条消息。
     *
     * <p>以 USER 消息为"问答轮"的起点，逐个把 USER 下标当作候选裁剪点，找到<b>最早</b>的、
     * 使得到末尾的后缀 token 不超过预算的下标——这样能在预算内保住最多最近历史。
     * 起点落在 USER 上，保证不会把一轮问答从中间截断（不会出现"有答无问"的畸形上下文）。
     *
     * <p>token 口径与准入中间件共用同一个 {@link TokenCounter}，确保裁剪与准入用同一把尺子：
     * 裁剪的目标就是让下一轮的整包输入尽量落在准入上限内。
     *
     * @param context 当前上下文消息列表
     * @param budget  历史 token 预算上限
     * @return 需要丢弃的消息条数（等于选用 USER 起点下标）；预算充足返回 0；
     *         没有任何起点能满足预算时返回 {@code context.size()}，表示完整历史需要全部移出
     */
    private int messagesToDropForTokenBudget(List<Msg> context, int budget) {
        if (tokenCounter.countMessages(context) <= budget) {
            return 0;
        }
        for (int i = 0; i < context.size(); i++) {
            if (context.get(i).getRole() != MsgRole.USER) {
                continue;
            }
            // 只需判断这一个 USER 起点到末尾的后缀是否进预算。
            if (tokenCounter.countMessages(context.subList(i, context.size())) <= budget) {
                return i;
            }
        }
        // 连最新的完整问答都超预算时，允许使用空历史。
        return context.size();
    }

    /**
     * 找到下标 {@code from} 处或其后第一条 USER 消息的下标。
     *
     * <p>问答历史按 USER、ASSISTANT 交替排列，裁剪点必须落在 USER 消息上，
     * 否则会把一轮问答从中间截断，留下"有答无问"的畸形上下文误导模型。
     *
     * @param context 上下文消息列表
     * @param from    起始下标
     * @return USER 消息下标；找不到时返回 context.size()
     */
    private int firstUserAtOrAfter(List<Msg> context, int from) {
        for (int i = Math.max(0, from); i < context.size(); i++) {
            if (context.get(i).getRole() == MsgRole.USER) {
                return i;
            }
        }
        return context.size();
    }

    /**
     * 判断上下文是否是一组完整的问答轮：条数为偶数，且严格 USER、ASSISTANT 交替。
     *
     * <p>只有完整历史才能被"整体裁空"——若上下文里留有悬空的 USER（例如上一轮被拒后
     * 写入的半轮状态），整体裁空会丢掉本轮提问之外的有效信息，此时应保守放弃裁剪，
     * 保留原快照交给最终输入准入处理。
     *
     * @param context 当前上下文消息列表
     * @return 是否为完整问答历史
     */
    private boolean isCompleteHistory(List<Msg> context) {
        if (context.isEmpty() || context.size() % 2 != 0) {
            return false;
        }
        for (int index = 0; index < context.size(); index += 2) {
            if (context.get(index).getRole() != MsgRole.USER
                    || context.get(index + 1).getRole() != MsgRole.ASSISTANT) {
                return false;
            }
        }
        return true;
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
