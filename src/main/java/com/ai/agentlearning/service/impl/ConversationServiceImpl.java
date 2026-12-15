package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.dto.AnswerResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.StreamChunk;
import com.ai.agentlearning.exception.InputTokenBudgetExceededException;
import com.ai.agentlearning.memory.MemoryRecall;
import com.ai.agentlearning.memory.MemoryRun;
import com.ai.agentlearning.memory.MemoryStore;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ConversationService;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import jakarta.annotation.Resource;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/**
 * 编排会话、轮次持久化和 AgentScope 流式调用的对话业务实现。
 *
 * <p>事件序列：{@code start}（带 sessionId）→ 若干 {@code delta}（正文分片）→
 * {@code done}（完整回答）或 {@code error}（已脱敏的失败原因）。事件名与载荷全部由本层产出，
 * Controller 只做 SSE 协议包装，避免业务协议泄漏到 HTTP 层。
 *
 * <p><b>两条出口的失败语义不同</b>，这是本类最需要留意的设计点：
 * <ul>
 *   <li>流式（SSE）响应头一旦发出就是 200，失败只能转成流内 {@code error} 事件，
 *       否则客户端拿不到任何可读的错误体；</li>
 *   <li>非流式没有这个问题，失败必须<b>原样上抛</b>，由 {@code ApiExceptionHandler}
 *       转成 413/500 等真实状态码。</li>
 * </ul>
 * 因此 {@link #buildChunks} 不吞异常，吞异常这一步只在 {@link #askStream} 里做。
 *
 * <p><b>短期记忆的分工</b>：本类只负责把轮次落库（事实源）；压缩、冷启动恢复、
 * 输入 token 准入全部由挂在 Agent 上的中间件在每轮推理前完成，并写回同一个 Redis key，
 * 本类不参与其中任何一环。
 *
 * <p><b>长期记忆的分工</b>：本类只做三件事——调用模型前建 RUNNING 轮次并打记忆世代戳、
 * 触发召回、把成功轮次收口并提交本轮收集的记忆候选。注入模型输入由
 * {@code LongTermMemoryMiddleware} 完成，蒸馏与索引由 {@code MemoryWorker} 异步完成。
 *
 * <p><b>与参考分支的关键差异</b>：参考分支把「建轮次 + 打戳」和「收口 + 提交记忆」各自包在
 * 独立的 {@code @Transactional} 服务里。本分支没有会话锁与执行版本仲裁，
 * 因此把事务边界下沉到 {@link MemoryStore} 的 {@code accepted} / {@code committed} 上——
 * 每次记忆写入自身原子，轮次落库与记忆提交之间允许出现「轮次已成功、记忆未提交」的降级，
 * 这比让两个操作共享一个长事务更简单，也不会因记忆失败回滚已生成的回答。
 */
@Service
public class ConversationServiceImpl implements ConversationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationServiceImpl.class);

    /** 暂时固定的单用户标识；接入鉴权后应替换为可信的登录用户 ID。 */
    private static final String FIXED_USER_ID = "agent-learning-user";

    /**
     * 执行版本号。本分支不实现重试接管（一轮只执行一次），固定为 1。
     *
     * <p>保留这个字段而不是去掉，是为了让长期记忆的授权复核 SQL 口径与参考分支一致：
     * {@code MemoryRecall.prepare} 与 {@code MemoryStore.committed} 都按
     * {@code turn_id + attempt_no + memory_epoch} 定位唯一一次执行，改口径会让两处校验失去意义。
     */
    private static final int ATTEMPT_NO = 1;

    /** Agent 调用入口：封装 ReActAgent 与运行时上下文装配。 */
    @Resource
    private AgentRuntime agentRuntime;
    /** 轮次数据访问层：写 RUNNING 轮次、收口为 SUCCEEDED。 */
    @Resource
    private TurnRepository turnRepository;
    /** 会话数据访问层：写轮次前确保会话行存在（turn 表外键要求）。 */
    @Resource
    private ConversationSessionRepository sessionRepository;
    /** 长期记忆召回：每轮开始时把与本轮相关的历史事实准备进 {@link MemoryRun}。 */
    @Resource
    private MemoryRecall memoryRecall;
    /** 长期记忆存储：给轮次打记忆世代戳、提交本轮候选、投递蒸馏任务。 */
    @Resource
    private MemoryStore memoryStore;

    /**
     * 以流式方式执行一轮问答。
     *
     * <p>本方法只组装事件流，<b>不发起模型调用</b>：返回的 Flux 是冷流，
     * 真正生成发生在被订阅的那一刻。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 本轮事件流；首元素是带 sessionId 的 {@code start} 事件
     */
    @Override
    public Flux<StreamChunk> askStream(QuestionRequest request) {
        String sessionId = resolveSessionId(request.sessionId());
        // start 帧先于模型调用发出：前端能立刻拿到 sessionId，后续轮次必须带着它才能续上同一份短期记忆。
        return Flux.concat(
                Flux.just(new StreamChunk("start", Map.of("sessionId", sessionId))),
                buildChunks(sessionId, request.question())
                        // 只在流式出口吞异常：SSE 响应头已是 200，失败只能以 error 事件告知。
                        .onErrorResume(error -> Flux.just(failureChunk(sessionId, error))));
    }

    /**
     * 非流式执行一轮问答：订阅同一条事件流并取最终回答。
     *
     * <p>直接订阅 {@link #buildChunks} 而不是 {@link #askStream}：后者会把失败转成
     * {@code error} 事件，异常类型就此丢失，HTTP 层只能一律返回 500。
     * 这里保留原始异常，token 超限才能由 {@code ApiExceptionHandler} 映射成 413。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 会话标识与完整回答
     * @throws InputTokenBudgetExceededException 整包输入超过 token 上限
     * @throws IllegalStateException             模型没有返回文本回答
     */
    @Override
    public AnswerResponse ask(QuestionRequest request) {
        String sessionId = resolveSessionId(request.sessionId());
        StreamChunk last = buildChunks(sessionId, request.question()).blockLast();
        if (last == null || !"done".equals(last.event())) {
            throw new IllegalStateException("模型没有返回文本回答");
        }
        return new AnswerResponse(sessionId, String.valueOf(last.data().get("answer")));
    }

    /**
     * 把 AgentScope 事件流翻译成前端约定的事件，并把轮次收口挂在最终结果事件上。
     *
     * <p>只有成功收到 {@code AgentResultEvent} 才把轮次收口为 SUCCEEDED：失败或取消不会产出该事件，
     * 留下的 RUNNING 行不会被冷启动恢复读取（恢复只查 SUCCEEDED），因此不会污染上下文。
     * <b>本方法不吞异常</b>，失败语义由两个出口各自决定。
     *
     * @param sessionId 本轮会话标识
     * @param question  本轮用户提问
     * @return 事件流；失败时以错误信号终止
     */
    private Flux<StreamChunk> buildChunks(String sessionId, String question) {
        // committed 用来区分「正常完成」与「流结束但没拿到最终结果」两种终止路径：
        // 后者必须转成错误，不能让前端以为回答已经结束。
        AtomicBoolean committed = new AtomicBoolean();
        String turnId = UUID.randomUUID().toString();
        MemoryRun run = beginTurn(sessionId, turnId, question);
        return agentRuntime.streamEvents(FIXED_USER_ID, sessionId, question, run)
                // 先过滤再 map：无关事件不下发，避免协议细节泄漏到 HTTP 层之外。
                .filter(event -> event instanceof TextBlockDeltaEvent || event instanceof AgentResultEvent)
                .map(event -> translate(event, sessionId, turnId, run, committed))
                .concatWith(Flux.defer(() -> committed.get() ? Flux.empty()
                        : Flux.error(new IllegalStateException("模型事件流结束但没有最终结果"))));
    }

    /**
     * 为本轮建立轮次记录并准备长期记忆。
     *
     * <p>顺序不能换：先建 RUNNING 轮次，再打记忆世代戳，最后召回。
     * 召回的前置校验要求「本轮确实处于 RUNNING 且世代戳匹配」，
     * 少任何一步都会让本轮静默地不注入长期记忆。
     *
     * <p>三步中任意一步失败都只告警、继续本轮问答：长期记忆是增益，
     * 不该因为它失败而让用户提问报错。此时 {@code run.epoch} 保持 0，
     * 注入中间件与 {@code memory_save} 工具都会识别为「本轮不启用记忆」。
     *
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param question  本轮用户提问
     * @return 本轮长期记忆运行时上下文；未启用记忆时 {@code epoch} 为 0
     */
    private MemoryRun beginTurn(String sessionId, String turnId, String question) {
        MemoryRun run = new MemoryRun(FIXED_USER_ID, question, turnId, ATTEMPT_NO);
        try {
            // 会话行必须先存在：turn.fk_turn_conversation 外键要求 session_id 指向真实会话。
            // 首轮提问时 sessionId 是刚生成的，库里没有对应行，直接插 turn 会外键失败。
            sessionRepository.ensureExists(sessionId, FIXED_USER_ID, titleOf(question));
            turnRepository.insertRunning(sessionId, turnId, FIXED_USER_ID, question, ATTEMPT_NO);
            // 把当前记忆世代抄到轮次上；记忆未开启时该列保持 NULL，本轮不参与记忆。
            memoryStore.accepted(FIXED_USER_ID, turnId);
            memoryRecall.prepare(run);
        } catch (RuntimeException error) {
            LOGGER.warn("长期记忆准备失败，本轮不注入记忆：session={} type={}",
                    sessionId, error.getClass().getSimpleName());
        }
        return run;
    }

    /**
     * 把单个 AgentScope 事件翻译为前端事件。
     *
     * <p>只处理正文分片与最终结果两类事件；{@code AgentStartEvent}、{@code TextBlockStartEvent}
     * 等对前端没有意义，已在上游 filter 里丢弃。
     *
     * @param event     AgentScope 事件；调用方保证只会传入分片或最终结果事件
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param run       本轮长期记忆运行时上下文
     * @param committed 是否已提交最终回答
     * @return 对应的事件
     */
    private StreamChunk translate(AgentEvent event, String sessionId, String turnId,
            MemoryRun run, AtomicBoolean committed) {
        if (event instanceof TextBlockDeltaEvent delta) {
            // 分片可能为 null（模型返回空块），统一成空串，避免前端做 null 判断。
            String text = delta.getDelta() == null ? "" : delta.getDelta();
            return new StreamChunk("delta", Map.of("text", text));
        }
        // 走到这里说明 AgentScope 已完成状态写回，Redis 里是最新上下文。
        AgentResultEvent result = (AgentResultEvent) event;
        String answer = commitAnswer(turnId, result, run);
        committed.set(true);
        return new StreamChunk("done", Map.of("sessionId", sessionId, "answer", answer));
    }

    /**
     * 把 RUNNING 轮次收口为 SUCCEEDED，并提交本轮收集的长期记忆候选。
     *
     * <p>模型返回空回答按失败处理：不能把空回答落成 SUCCEEDED，
     * 否则冷恢复会拿到一个没有内容的轮次。此时轮次停在 RUNNING，由后续人工或运维清理。
     *
     * <p><b>两段写入各自降级</b>：轮次收口失败就放弃提交记忆（{@code committed} 依赖
     * 「本轮已 SUCCEEDED」这一前提，轮次没落库时它查不到来源行）；记忆提交失败只告警，
     * 回答已经生成，不能因为记忆写不进去而让本轮对话报错。
     *
     * @param turnId 本轮轮次标识
     * @param event  AgentScope 最终结果事件
     * @param run    本轮长期记忆运行时上下文
     * @return 本轮完整回答
     * @throws IllegalStateException 模型没有返回文本回答
     */
    private String commitAnswer(String turnId, AgentResultEvent event, MemoryRun run) {
        Msg result = event.getResult();
        String answer = result == null ? null : result.getTextContent();
        if (answer == null || answer.isBlank()) {
            throw new IllegalStateException("模型没有返回文本回答");
        }
        try {
            if (!turnRepository.markSucceeded(turnId, answer)) {
                // 没有匹配到 RUNNING 行：轮次已被别处收口或从未落库。记忆提交失去前提，直接跳过。
                LOGGER.warn("轮次收口未命中 RUNNING 行，跳过记忆提交：turn={}", turnId);
                return answer;
            }
        } catch (RuntimeException error) {
            // 落库失败只告警：回答已经生成，不能因事实源写入失败而让本轮对话报错。
            // 代价是冷恢复会少这一轮历史，属于可接受的降级。
            LOGGER.warn("成功轮次落库失败，冷恢复将少一轮历史：turn={} err={}",
                    turnId, error.getClass().getSimpleName());
            return answer;
        }
        try {
            // 提交本轮 memory_save 收集的候选，并投递空闲蒸馏任务。
            memoryStore.committed(run);
        } catch (RuntimeException error) {
            LOGGER.warn("长期记忆提交失败，本轮候选丢失：turn={} err={}",
                    turnId, error.getClass().getSimpleName());
        }
        return answer;
    }

    /**
     * 把流内错误转成稳定的 SSE 文案。
     *
     * <p>只回脱敏文案：原始异常可能含模型服务地址或密钥片段。token 超限是确定性的——
     * 同一输入重试必然再次超限，因此 {@code retryable=false}，引导用户精简输入或开新会话。
     *
     * @param sessionId 本轮会话标识
     * @param error     流内错误
     * @return {@code error} 事件
     */
    private StreamChunk failureChunk(String sessionId, Throwable error) {
        boolean tokenExceeded = error instanceof InputTokenBudgetExceededException;
        String reason = tokenExceeded ? error.getMessage() : "生成失败，请稍后重试";
        LOGGER.warn("流式轮次失败，session={}, type={}", sessionId, error.getClass().getSimpleName());
        return new StreamChunk("error", Map.of("message", reason, "retryable", false));
    }

    /**
     * 用首条提问生成会话标题；agent_conversation.title 为 NOT NULL 且最长 200 字符。
     *
     * <p>只在会话首次创建时使用（{@code ensureExists} 内部保证已存在则不覆盖），
     * 因此后续轮次不会用新提问把标题改掉。
     *
     * @param question 用户提问
     * @return 截断到 200 字符以内的标题；提问为空白时回退为固定文案
     */
    private String titleOf(String question) {
        if (question == null || question.isBlank()) {
            return "新会话";
        }
        String trimmed = question.strip();
        return trimmed.length() <= 200 ? trimmed : trimmed.substring(0, 200);
    }

    /**
     * 首次提问才生成会话 ID；同一会话复用调用方传来的 ID 以共享短期记忆。
     *
     * @param sessionId 调用方传入的会话标识，可为 null 或空串
     * @return 可用的会话标识
     */
    private String resolveSessionId(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
    }
}
