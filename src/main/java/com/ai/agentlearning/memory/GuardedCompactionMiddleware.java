package com.ai.agentlearning.memory;

import com.ai.agentlearning.config.MemoryProperties;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 会话内压缩守卫中间件——本分支讲解「摘要和最近几轮放在同一个 Redis key」的核心。
 *
 * <p><b>它解决什么</b>：长会话里原文消息不断累积，最终会撑爆模型输入窗口。本组件在每轮推理前
 * 调用 harness 的 {@link ConversationCompactor}，把较早的若干轮压成一段摘要，再把压缩结果
 * <b>写回 {@code AgentState.context}</b>。由于 AgentState 由 RedisAgentStateStore 整体序列化到
 * 同一个 Redis key，因此摘要消息（name={@code __compaction_summary__}）和保留的 USER/ASSISTANT
 * 原文落在<b>同一个 key 的同一个 context 数组</b>里——这正是与另一套「摘要单独存 MySQL」方案的根本区别。
 *
 * <p><b>为什么要守卫</b>：SDK 2.0.4 起压缩失败时会用 {@code (Summary unavailable)} 占位串照常提交，
 * 且早期版本没有「摘要不比原文短」判定，属于反模式。本组件复用 SDK 压缩器（不 fork、不重写压缩逻辑），
 * 只在提交点前插三道守卫：G1 摘要非空且非占位串；G2 压缩后 token 确实收缩至少 minShrinkRatio；
 * G3 连续失败次数未达熔断阈值（跨实例共享计数）。任一守卫不过就<b>不写回 context</b>，原文完整保留，
 * 失败计数 +1，下一轮自动重试。
 *
 * <p><b>执行位置</b>：order=4。SDK 语义是 order 越大越靠外层、越先执行，故本守卫在冷恢复(5)之后、
 * token 准入(0)之前执行——恢复进来的历史先可见才能被纳入 token 保护，后续注入的内容不被本轮摘要改写。
 */
@Component
public class GuardedCompactionMiddleware implements MiddlewareBase {

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardedCompactionMiddleware.class);

    /** SDK 压缩占位串：摘要不可用，G1 判为无效摘要。 */
    private static final String PLACEHOLDER_UNAVAILABLE = "(Summary unavailable)";
    /** SDK 压缩占位串前缀：摘要失败，G1 判为无效摘要。 */
    private static final String PLACEHOLDER_FAILED_PREFIX = "(Summarization failed:";

    /** 压缩模型：与问答共用同一模型实例即可（摘要只是普通的一次模型调用）。 */
    @Resource
    private Model compactionModel;
    /** 短期记忆配置：触发阈值、保留带宽、守卫阈值全部来自这里。 */
    @Resource
    private MemoryProperties properties;
    /** 连续失败计数：Redis 共享，支撑跨实例的熔断语义。 */
    @Resource
    private CompactionFailureCounter failureCounter;

    /** 指标注册中心：观测压缩提交/拒绝/熔断等结果。 */
    @Resource
    private MeterRegistry meterRegistry;
    /** 观测指标：压缩成功提交的次数。 */
    private Counter submittedCounter;
    /** 供 ConversationCompactor 构造用的 workspace；本分支不做文件式长期记忆，故只给本地临时目录。 */
    private WorkspaceManager workspaceManager;

    /**
     * 依赖注入完成后初始化指标与本地 workspace 目录。
     *
     * <p>WorkspaceManager 在 core+harness 组合下仅用于压缩前的记忆落盘（本分支未启用文件式长期记忆），
     * 用一个本地临时目录构造即可满足 ConversationCompactor 的构造依赖；它不承载会话状态，
     * 会话状态始终在 Redis 的 AgentState 里。放在 {@code @PostConstruct} 是因为 counter 注册
     * 依赖注入进来的 meterRegistry，字段注入先于本方法完成。
     */
    @PostConstruct
    public void init() {
        this.submittedCounter = meterRegistry.counter("agent.memory.compaction.submitted");
        this.workspaceManager = new WorkspaceManager(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),
                "agent-learning-short-term-workspace"));
    }

    /**
     * order=4：冷恢复(5)之后、token 准入(0)之前。
     *
     * @return 固定返回 4
     */
    @Override
    public int order() {
        return 4;
    }

    /**
     * 每轮推理前的压缩入口（SDK MiddlewareBase 钩子）。
     *
     * <p>流程：解析会话 → G3 熔断前置检查 → 拆出 system 消息（压缩只作用于对话部分）→
     * 调 SDK ConversationCompactor 压缩 → 三道守卫判定 → 仅全部通过时把压缩结果写回 state.context
     * 并用新 context 构造 ReasoningInput 放行。任何异常、无收益或已熔断都走 next.apply(input) 原样放行，
     * 绝不把坏摘要写入 context，保证压缩子系统的故障不影响主对话链路（商用级失败语义）。
     *
     * @param agent 当前 Agent
     * @param ctx   运行时上下文，提供会话标识与 AgentState
     * @param input SDK 已组装好的输入
     * @param next  下游推理入口
     * @return 原始或压缩后的事件流；压缩失败时返回未改动 input 对应的流
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        final RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        final String sessionId = rc.getSessionId() != null ? rc.getSessionId() : "default";

        // G3 前置：已熔断的会话本轮直接跳过压缩，但主对话照常，不因记忆子系统故障阻断问答。
        if (failureCounter.get(sessionId) >= properties.getCompaction().getMaxConsecutiveFailures()) {
            LOGGER.warn("压缩熔断中，跳过本轮压缩：session={}", sessionId);
            return next.apply(input);
        }

        // 拆出 system 消息：压缩只作用于对话部分，system 提示不属于可压缩的历史。
        Msg systemMsg = null;
        List<Msg> conversation;
        List<Msg> messages = input.messages();
        if (messages != null && !messages.isEmpty()
                && messages.getFirst().getRole() == MsgRole.SYSTEM) {
            systemMsg = messages.getFirst();
            conversation = new ArrayList<>(messages.subList(1, messages.size()));
        } else {
            conversation = messages != null ? new ArrayList<>(messages) : new ArrayList<>();
        }
        final Msg sys = systemMsg;
        final int originalTokens = TokenCounterUtil.calculateToken(conversation);

        // 复用 SDK 压缩器：只提供模型与 workspace，压缩算法完全交给 harness，不 fork。
        MemoryFlushManager flushManager = new MemoryFlushManager(workspaceManager, compactionModel);
        ConversationCompactor compactor = new ConversationCompactor(compactionModel, flushManager);
        CompactionConfig config = sdkCompactionConfig();

        return Flux.defer(() -> compactor
                .compactIfNeeded(rc, conversation, config, agent.getName(), sessionId)
                .onErrorResume(error -> {
                    // 压缩调用异常：不提交 + 失败计数 +1（不熔断主链）。
                    LOGGER.warn("压缩调用异常，保留原上下文：session={} err={}",
                            sessionId, error.getClass().getSimpleName());
                    failureCounter.increment(sessionId, failureTtl());
                    return Mono.just(Optional.empty());
                })
                .flatMapMany(opt -> {
                    if (opt.isEmpty()) {
                        // 未触发压缩（token 未超阈值）：本轮无压缩，不算失败。
                        return next.apply(input);
                    }
                    List<Msg> compacted = opt.get();

                    // 三道守卫任一不过：不写回 context，保留原文，失败计数 +1。
                    String reject = guard(originalTokens, compacted);
                    if (reject != null) {
                        long n = failureCounter.increment(sessionId, failureTtl());
                        LOGGER.warn("压缩守卫拒绝提交（保留原上下文）：session={} reason={} failures={}",
                                sessionId, reject, n);
                        return next.apply(input);
                    }

                    // 唯一提交点：把压缩结果写回 AgentState.context。
                    // 因为 state 由 RedisAgentStateStore 整体序列化，摘要消息与保留原文从此同处一个 Redis key。
                    AgentState state = RuntimeContext.resolveAgentState(rc, agent);
                    if (state == null) {
                        LOGGER.warn("压缩守卫：AgentState 为空，跳过提交：session={}", sessionId);
                        return next.apply(input);
                    }
                    state.contextMutable().clear();
                    state.contextMutable().addAll(compacted);
                    failureCounter.reset(sessionId);
                    submittedCounter.increment();
                    LOGGER.info("压缩守卫通过并提交：session={} msgs={}->{}",
                            sessionId, conversation.size(), compacted.size());

                    // 同步替换本次 ReasoningInput，让本轮后续环节与下一轮都看到压缩后的上下文。
                    List<Msg> newMessages = new ArrayList<>();
                    if (sys != null) {
                        newMessages.add(sys);// 添加 system 消息
                    }
                    newMessages.addAll(compacted);
                    return next.apply(new ReasoningInput(newMessages, input.tools(), input.options()));// 添加提问消息和tools
                }));
    }

    /**
     * 三道守卫：全部通过返回 null，否则返回拒绝原因（用于日志与指标）。
     *
     * <p>包级可见供单元测试直接喂入占位串/空摘要/无收益输入验证拒绝语义，不改生产行为。
     *
     * @param originalTokens 压缩前对话部分的 token 数，作为收益判定的基准
     * @param compacted      SDK 压缩器返回的压缩后消息列表
     * @return null 表示全部守卫通过可以提交；非 null 为拒绝原因（写入日志，便于按原因排查）
     */
    String guard(int originalTokens, List<Msg> compacted) {
        // G1：找到摘要消息，正文非空且非 SDK 占位串。
        Msg summaryMsg = null;//记录摘要压缩消息
        for (Msg msg : compacted) {//遍历压缩后的消息列表
            //SUMMARY_MSG_NAME = "__compaction_summary__";即摘要压缩的key
            if (ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName())) {
                summaryMsg = msg;
                break;
            }
        }
        if (summaryMsg == null) {
            return "no_summary_message";
        }
        // G1.1：摘要消息正文。
        String summaryText = summaryMsg.getTextContent() == null ? "" : summaryMsg.getTextContent().strip();
        if (summaryText.isEmpty()) {
            return "empty_summary";
        }
        if (summaryText.contains(PLACEHOLDER_UNAVAILABLE)
                || summaryText.contains(PLACEHOLDER_FAILED_PREFIX)) {
            return "placeholder_summary";
        }
        // G2：压缩后的token数（压后 token < 原 token ×(1 - minShrinkRatio)）。
        int compactedTokens = TokenCounterUtil.calculateToken(compacted);
        // 计算最小允许的 token 数，即原 token 数减去最小收缩比例，比如 minShrinkRatio=0.2表示至少收缩 20%，用原始 token 数计算*0.8（1-minShrinkRatio），如果压缩后都超过了最小允许的 token 数，则拒绝压缩。
        int minAllowed = (int) Math.ceil(originalTokens * (1.0 - properties.getCompaction().getMinShrinkRatio()));
        // G2.1：压缩后 token 数大于等于最小允许的 token 数，则放弃压缩，不压了，用原文。
        if (compactedTokens >= minAllowed) {
            return "no_shrink";//未压缩
        }
        // G3 已在入口前置检查，此处不重复。
        return null;
    }

    /**
     * 构造 SDK 压缩配置：触发与保留阈值来自配置，不启用文件落盘/offload。
     *
     * <p>{@code flushBeforeCompact}/{@code offloadBeforeCompact} 关闭是因为本分支的长期记忆
     * 不走文件式 workspace，会话状态只在 Redis 的 AgentState 里，启用落盘只会多出无用的磁盘写。
     *
     * @return 交给 harness 压缩器的配置
     */
    private CompactionConfig sdkCompactionConfig() {
        MemoryProperties.Compaction cc = properties.getCompaction();
        CompactionConfig.Builder builder = CompactionConfig.builder()
                .triggerTokens(cc.getTriggerTokens())
                .keepTokens(cc.getKeepTokens())
                .flushBeforeCompact(false)
                .offloadBeforeCompact(false);
        if (cc.getTriggerMessages() != null) {
            builder.triggerMessages(cc.getTriggerMessages());
        }
        return builder.build();
    }

    /**
     * 失败计数的存活时长：覆盖一个熔断冷却窗口，到期自动清零避免永久熔断。
     *
     * @return 失败计数键的 TTL
     */
    private Duration failureTtl() {
        return Duration.ofHours(properties.getCompaction().getFailureTtlHours());
    }
}
