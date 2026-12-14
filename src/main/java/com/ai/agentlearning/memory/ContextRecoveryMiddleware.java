package com.ai.agentlearning.memory;

import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.repository.TurnRepository;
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
import jakarta.annotation.PostConstruct;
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
 * 用户续问时模型就没有历史，答非所问。而 MySQL 的 {@code turn} 表保存了每轮真实的
 * user_message / answer——这是现成的事实源，本组件负责在热状态缺失时用它重建 AgentState。
 * 热状态何时会过期由 {@code TtlAgentStateStore} 的滑动空闲 TTL 决定：会话真正空闲超过
 * {@code agent.memory.state-idle-ttl-hours} 后键自动消失，本中间件才会被触发。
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
 * <p><b>order=5</b>：在<b>本应用注册的业务中间件里</b>最外层、最先执行，保证恢复的历史先进入 input，
 * 压缩守卫(4)才看得到。注意它不是全链最外层——SDK 的 {@code ReActAgent} 构造函数会额外前置一个
 * {@code GracefulShutdownMiddleware}（用默认 order=1），且构造函数<b>不再重排序</b>，
 * 因此实际执行顺序是：GracefulShutdown → 本中间件(5) → 压缩守卫(4) → token 准入(0) → reasoningStream。
 * order 降序只在 {@code Builder.build()} 里对用户注册的那批中间件生效。
 *
 * <p><b>next 是链上下一环而非终点</b>：{@code MiddlewareChain.build} 把中间件逐层包成嵌套
 * {@code Function}，因此本中间件的 {@code next} 指向压缩守卫(4)，压缩守卫的 {@code next}
 * 指向 token 准入(0)，后者的 {@code next} 才是真正发起模型调用的 {@code reasoningStream}。
 * 热状态分支的 {@code next.apply(input)} 是<b>原样放行</b>：{@code input.messages()} 此刻已由 SDK
 * 组装成「system + state.context 全部历史 + 本轮提问」，本中间件不改一个元素；返回的是
 * {@code Flux<AgentEvent>}（模型输出事件流），而不是消息列表。恢复历史只在冷启动分支通过
 * {@code merged.addAll} 与 {@code state.contextMutable().addAll} 注入。
 *
 * <p><b>为何一轮拆成两条 Msg 并按轮分组</b>：SDK 的 {@code Msg.role} 是单个枚举值，
 * 一轮问答在数据模型上必须表达为 USER + ASSISTANT 两条，这不是可选项。分组（{@code List<List<Msg>>}）
 * 则是为了裁剪时「整轮同进同出」——{@code Msg} 没有任何轮次归属字段（id 是随机 UUID、
 * metadata 为空、turn_id 未读出），一旦拍平成 {@code List<Msg>} 就再也分不清哪些条属于同一轮，
 * 逐条裁剪会留下「有回答没有问题」的半轮（实测可复现），模型会把它当成对某问题的回应而答非所问。
 * 代价是每多一条 Msg 多付 7~9 token 固定开销（{@code MESSAGE_OVERHEAD=5} + role 名），换取问答对不被拆开。
 */
@Component
public class ContextRecoveryMiddleware implements MiddlewareBase {

    private static final Logger LOGGER = LoggerFactory.getLogger(ContextRecoveryMiddleware.class);

    /** 轮次数据访问层：读 MySQL 最近 SUCCEEDED 轮次。不直接依赖 Mapper，「哪些行可恢复」的判据收在 Repository。 */
    @Resource
    private TurnRepository turnRepository;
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

    /**
     * 依赖注入完成后注册计数器。
     *
     * <p>放在 {@code @PostConstruct} 而不是字段声明处：counter 的注册依赖注入进来的
     * {@code meterRegistry}，字段注入的赋值发生在本方法之前，这里可以安全使用。
     */
    @PostConstruct
    public void init() {
        this.recoveredCounter = meterRegistry.counter("agent.memory.context.recovered");
        this.truncatedCounter = meterRegistry.counter("agent.memory.context.recovery.truncated");
    }

    /**
     * order=5：在<b>本应用注册的业务中间件里</b>最外层、最先执行，保证恢复的历史先进入 input，
     * 压缩守卫(4) 才看得到。
     *
     * <p>它<b>不是</b>全链最外层：SDK 的 {@code ReActAgent} 构造函数会额外前置一个
     * {@code GracefulShutdownMiddleware}（用默认 order=1），且构造函数不再重排序，
     * 因此实际执行顺序是 GracefulShutdown(1) → 本中间件(5) → 压缩守卫(4) → token 准入(0) → reasoningStream。
     * order 降序只在 {@code Builder.build()} 里对用户注册的那批中间件生效。
     *
     * @return 固定返回 5
     */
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
     * <p><b>「每次都进 onReasoning」≠「每次都恢复」</b>：onReasoning 是 AgentScope 中间件 5 个钩子之一，
     * 拦截推理阶段（LLM 调用 + 流式输出解析）。框架在 ReActAgent 推理循环里每次准备调模型前
     * 构造一条中间件链并执行，因此一轮用户提问里 ReAct 每推理一次就过一遍本链一次
     * （模型 → 工具 → 再推理，会有多次）。但真正的恢复只在冷启动那一轮发生，
     * 热状态轮次在 {@link #needsRecovery} 处就零查库放行。
     *
     * @param agent 当前 Agent
     * @param ctx   运行时上下文，提供会话标识与 AgentState
     * @param input SDK 已组装好的输入
     * @param next  下游推理入口
     * @return 原始事件流；恢复成功时用前置了历史消息的新 input
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        final RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        String sessionId = rc.getSessionId();
        if (sessionId == null || "default".equals(sessionId)) {
            return next.apply(input);//我这一环什么都不改，原样交给下一环」
        }
        AgentState state = RuntimeContext.resolveAgentState(rc, agent);
        // 冷启动：从 MySQL 恢复历史消息。如果state中有历史消息，则不需要冷启动，直接把这轮次提问消息加上历史消息返回
        if (!needsRecovery(state)) {
            // 热状态命中：绝大多数正常轮次走这里，零查询、零注入。
            return next.apply(input);
        }
        // 从 MySQL 按轮次倒序读取最近 N 轮（最新在前），并按轮次正序重建 USER/ASSISTANT 消息对。

        List<Msg> history;
        int totalMsgs = 0;
        try {
            int limit = properties.getContext().getRecoveryTurnLimit() == null
                    ? 10 : properties.getContext().getRecoveryTurnLimit();
            // Repository 按 id 倒序返回最近 N 轮（最新在前），重建需按时间正序，故反转。
            List<Turn> turns = new ArrayList<>(
                    turnRepository.findRecentSucceeded(sessionId, limit));
            Collections.reverse(turns);
            // 按轮次重建消息对并按 token 计算总长度。
            List<List<Msg>> turnMsgs = rebuildTurnMessages(turns);
            totalMsgs = turnMsgs.stream().mapToInt(List::size).sum();
            //按 token 预算裁剪：从最新轮往旧累加，超预算即停、整轮丢弃。
            history = applyTokenBudget(turnMsgs, resolveRecoveryMaxTokens());
        } catch (Exception error) {
            // 恢复是尽力而为：DB 故障按空上下文继续，不阻断对话主链。
            LOGGER.warn("会话状态冷启动恢复失败，按空上下文继续：session={} err={}",
                    sessionId, error.getClass().getSimpleName());
            return next.apply(input);
        }

        int droppedMsgs = totalMsgs - history.size();
        //表示有消息被裁剪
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
     *
     * @param state 当前会话的 AgentState；可能为 null（状态尚未创建）
     * @return true 表示热状态缺失，需要从 MySQL 恢复
     */
    private boolean needsRecovery(AgentState state) {
        if (state == null || state.getContext() == null || state.getContext().isEmpty()) {
            return true;
        }
        return state.getContext().size() == 1
                && state.getContext().getFirst().getRole() == MsgRole.USER;
    }

    /**
     * 把 SUCCEEDED 轮次重建为按轮分组的时间正序 USER/ASSISTANT 消息对。
     *
     * @param turns 时间正序的已完成轮次
     * @return 按轮分组的消息对；内容不完整的轮次被跳过
     */
    private List<List<Msg>> rebuildTurnMessages(List<Turn> turns) {
        List<List<Msg>> groups = new ArrayList<>(turns.size());
        for (Turn turn : turns) {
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
     *
     * @return 恢复注入的 token 预算
     */
    private int resolveRecoveryMaxTokens() {
        Integer configured = properties.getContext().getRecoveryMaxTokens();
        if (configured != null) {
            return configured;
        }
        return properties.getCompaction().getKeepTokens();
    }
}
