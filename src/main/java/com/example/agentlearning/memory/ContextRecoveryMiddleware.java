package com.example.agentlearning.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 会话状态冷启动恢复中间件——短期记忆的「事实源回灌」防线。
 *
 * <p><b>问题</b>：会话内短期记忆热状态只存在 Redis 的 AgentState。一旦该 key 被驱逐或过期，
 * 用户续问时模型就没有历史，答非所问。而 MySQL 的 conversation_turn 表保存了每轮真实的
 * user_message / answer——这是现成的事实源，本组件负责在热状态缺失时用它重建 AgentState。
 *
 * <p><b>触发判据</b>：只有当 state.context 里「除本轮输入外没有任何历史」时才判定为冷启动。
 * 不能用「context 非空」判断——SDK 在进入中间件链之前就已把本轮输入写进 context，
 * 所以任何中间件看到的 context 至少含本轮提问，「非空即热」恒为真，恢复会从不触发。
 *
 * <p><b>恢复策略</b>：按会话查最近 N 个 SUCCEEDED 轮次，重建为 USER/ASSISTANT 消息对，
 * 从最新轮往旧累加 token，超预算的整轮丢弃（不拆分问答对），连最新一轮都超预算则完全不注入。
 * 恢复的历史既插入本次 ReasoningInput，也写入 state.context——由 RedisAgentStateStore
 * 整体序列化到与摘要相同的那个 Redis key，下一轮即为热状态，零数据库查询。
 *
 * <p><b>order=5</b>：全链最外层、最先执行，保证恢复的历史先进入 input，压缩守卫(4)才看得到。
 */
@Component
public class ContextRecoveryMiddleware implements MiddlewareBase {

    private static final Logger LOGGER = LoggerFactory.getLogger(ContextRecoveryMiddleware.class);

    /** 轮次持久化 Mapper：读 MySQL 最近 SUCCEEDED 轮次。 */
    @Resource
    private ConversationTurnMapper turnMapper;
    /** 短期记忆配置：恢复条数与 token 预算。 */
    @Resource
    private MemoryProperties properties;
    /** 指标注册中心。 */
    @Resource
    private MeterRegistry meterRegistry;

    /** 有恢复发生才 +1，热状态轮次不计。 */
    private Counter recoveredCounter;
    /** 因 token 预算裁剪（或整批放弃）而 +1，观测「恢复被预算约束」的频次。 */
    private Counter truncatedCounter;

    /** 依赖注入完成后注册计数器。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.recoveredCounter = meterRegistry.counter("agent.memory.context.recovered");
        this.truncatedCounter = meterRegistry.counter("agent.memory.context.recovery.truncated");
    }

    /** order=5：全链最外层、最先执行。 */
    @Override
    public int order() {
        return 5;
    }

    /**
     * 每轮推理前的恢复入口（SDK MiddlewareBase 钩子）。
     *
     * <p>流程：解析会话 → 判冷启动 → 热状态直接放行（零 DB 查询）→ 否则查 MySQL 成功轮次 →
     * 重建并按 token 预算整轮裁剪 → 前置进 input.messages() 且写入 state.context → 放行。
     * 任何异常都原样放行，恢复失败绝不影响主对话链路。
     *
     * @return 原始事件流；恢复成功时用前置了历史消息的新 input
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        final RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        String sessionId = rc.getSessionId();
        if (sessionId == null || "default".equals(sessionId)) {
            return next.apply(input);
        }
        AgentState state = RuntimeContext.resolveAgentState(rc, agent);
        if (!needsRecovery(state)) {
            // 热状态命中：绝大多数正常轮次走这里，零查询、零注入。
            return next.apply(input);
        }

        List<Msg> history;
        int totalMsgs = 0;
        try {
            int limit = properties.getContext().getRecoveryTurnLimit() == null
                    ? 10 : properties.getContext().getRecoveryTurnLimit();
            List<ConversationTurn> turns = turnMapper.selectList(new LambdaQueryWrapper<ConversationTurn>()
                    .eq(ConversationTurn::getSessionId, sessionId)
                    .eq(ConversationTurn::getStatus, "SUCCEEDED")
                    .orderByDesc(ConversationTurn::getId)
                    .last("LIMIT " + limit));
            // 查询按 id 倒序取最近 N 轮，重建需按时间正序。
            Collections.reverse(turns);
            List<List<Msg>> turnMsgs = rebuildTurnMessages(turns);
            totalMsgs = turnMsgs.stream().mapToInt(List::size).sum();
            history = applyTokenBudget(turnMsgs, resolveRecoveryMaxTokens());
        } catch (Exception error) {
            // 恢复是尽力而为：DB 故障按空上下文继续，不阻断对话主链。
            LOGGER.warn("会话状态冷启动恢复失败，按空上下文继续：session={} err={}",
                    sessionId, error.getClass().getSimpleName());
            return next.apply(input);
        }

        int droppedMsgs = totalMsgs - history.size();
        if (droppedMsgs > 0) {
            truncatedCounter.increment();
            LOGGER.warn("冷启动恢复受 token 预算裁剪：session={} droppedMsgs={} keptMsgs={}",
                    sessionId, droppedMsgs, history.size());
        }
        if (history.isEmpty()) {
            // 首次提问（DB 无记录）或整批超预算：都不注入，绝不塞超预算内容。
            return next.apply(input);
        }

        // 保留框架放在首部的 system 消息，恢复历史插到本轮提问之前。
        List<Msg> merged = new ArrayList<>(input.messages() == null ? List.of() : input.messages());
        int historyIndex = !merged.isEmpty() && merged.getFirst().getRole() == MsgRole.SYSTEM ? 1 : 0;
        merged.addAll(historyIndex, history);
        // 同时写入 state.context：让恢复结果随 AgentState 一起持久化到同一个 Redis key。
        if (state != null) {
            state.contextMutable().addAll(0, history);
        }
        recoveredCounter.increment();
        LOGGER.info("会话状态冷启动恢复完成：session={} restoredMsgs={} droppedMsgs={}",
                sessionId, history.size(), droppedMsgs);
        return next.apply(new ReasoningInput(merged, input.tools(), input.options()));
    }

    /**
     * 判断本轮是否需要冷启动恢复。
     *
     * <p>state 缺失或 context 里「除本轮输入外无其他消息」即为冷启动。平台每次调用只传一条本轮
     * USER 消息，系统提示由 SDK 独立装配，不属于已持久化的问答历史。
     */
    private boolean needsRecovery(AgentState state) {
        if (state == null || state.getContext() == null || state.getContext().isEmpty()) {
            return true;
        }
        return state.getContext().size() == 1
                && state.getContext().getFirst().getRole() == MsgRole.USER;
    }

    /** 把 SUCCEEDED 轮次重建为按轮分组的时间正序 USER/ASSISTANT 消息对。 */
    private List<List<Msg>> rebuildTurnMessages(List<ConversationTurn> turns) {
        List<List<Msg>> groups = new ArrayList<>(turns.size());
        for (ConversationTurn turn : turns) {
            if (turn.getUserMessage() == null || turn.getUserMessage().isBlank()
                    || turn.getAnswer() == null || turn.getAnswer().isBlank()) {
                // 内容不完整的轮次不参与恢复，避免注入半轮问答误导模型。
                continue;
            }
            groups.add(List.of(
                    Msg.builder().role(MsgRole.USER).textContent(turn.getUserMessage()).build(),
                    Msg.builder().role(MsgRole.ASSISTANT).textContent(turn.getAnswer()).build()));
        }
        return groups;
    }

    /**
     * 按 token 预算裁剪：从最新轮往旧累加，超预算即停、整轮丢弃。
     *
     * <p>近期轮次对指代消解价值最高，牺牲最旧轮次代价最小；问答对必须同进同出，不能拆开。
     *
     * @param turnMsgs  按轮分组的历史（时间正序）
     * @param maxTokens 恢复 token 硬预算；&lt;=0 表示不限制
     * @return 预算内的时间正序扁平消息列表；连最新一轮都超预算时返回空列表
     */
    private List<Msg> applyTokenBudget(List<List<Msg>> turnMsgs, int maxTokens) {
        if (maxTokens <= 0) {
            return turnMsgs.stream().flatMap(List::stream).toList();
        }
        int keepFromIndex = turnMsgs.size();
        int accTokens = 0;
        for (int i = turnMsgs.size() - 1; i >= 0; i--) {
            int pairTokens = TokenCounterUtil.calculateToken(turnMsgs.get(i));
            if (accTokens + pairTokens > maxTokens) {
                break;
            }
            accTokens += pairTokens;
            keepFromIndex = i;
        }
        List<Msg> kept = new ArrayList<>();
        for (int i = keepFromIndex; i < turnMsgs.size(); i++) {
            kept.addAll(turnMsgs.get(i));
        }
        return kept;
    }

    /**
     * 恢复注入的 token 硬预算：优先显式配置，未配置时回落到压缩 keepTokens。
     *
     * <p>「恢复进来的原文」与「压缩后保留的原文」是同一性质的近期原文带宽，用同一口径最自洽，
     * 且保证恢复体积小于压缩触发阈值。
     */
    private int resolveRecoveryMaxTokens() {
        Integer configured = properties.getContext().getRecoveryMaxTokens();
        if (configured != null) {
            return configured;
        }
        return properties.getCompaction().getKeepTokens();
    }
}
