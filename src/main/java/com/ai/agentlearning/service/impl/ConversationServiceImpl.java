package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.dto.AnswerResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.StreamChunk;
import com.ai.agentlearning.exception.InputTokenBudgetExceededException;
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
 * <p><b>短期记忆的分工</b>：本类只负责把成功轮次落库（事实源）；压缩、冷启动恢复、
 * 输入 token 准入全部由挂在 Agent 上的中间件在每轮推理前完成，并写回同一个 Redis key，
 * 本类不参与其中任何一环。
 */
@Service
public class ConversationServiceImpl implements ConversationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationServiceImpl.class);

    /** 暂时固定的单用户标识；接入鉴权后应替换为可信的登录用户 ID。 */
    private static final String FIXED_USER_ID = "agent-learning-user";

    /** Agent 调用入口：封装 ReActAgent 与运行时上下文装配。 */
    @Resource
    private AgentRuntime agentRuntime;
    /** 轮次数据访问层：写入 SUCCEEDED 轮次供冷恢复。 */
    @Resource
    private TurnRepository turnRepository;
    /** 会话数据访问层：写轮次前确保会话行存在（turn 表外键要求）。 */
    @Resource
    private ConversationSessionRepository sessionRepository;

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
     * 把 AgentScope 事件流翻译成前端约定的事件，并把轮次落库挂在最终结果事件上。
     *
     * <p>只有成功收到 {@code AgentResultEvent} 才落 SUCCEEDED 轮次：失败或取消不会产出该事件，
     * 因此不会把半轮问答写进事实源。<b>本方法不吞异常</b>，失败语义由两个出口各自决定。
     *
     * @param sessionId 本轮会话标识
     * @param question  本轮用户提问
     * @return 事件流；失败时以错误信号终止
     */
    private Flux<StreamChunk> buildChunks(String sessionId, String question) {
        // committed 用来区分「正常完成」与「流结束但没拿到最终结果」两种终止路径：
        // 后者必须转成错误，不能让前端以为回答已经结束。
        AtomicBoolean committed = new AtomicBoolean();
        return agentRuntime.streamEvents(FIXED_USER_ID, sessionId, question)
                // 先过滤再 map：无关事件不下发，避免协议细节泄漏到 HTTP 层之外。
                .filter(event -> event instanceof TextBlockDeltaEvent || event instanceof AgentResultEvent)
                .map(event -> translate(event, sessionId, question, committed))
                .concatWith(Flux.defer(() -> committed.get() ? Flux.empty()
                        : Flux.error(new IllegalStateException("模型事件流结束但没有最终结果"))));
    }

    /**
     * 把单个 AgentScope 事件翻译为前端事件。
     *
     * <p>只处理正文分片与最终结果两类事件；{@code AgentStartEvent}、{@code TextBlockStartEvent}
     * 等对前端没有意义，已在上游 filter 里丢弃。
     *
     * @param event     AgentScope 事件；调用方保证只会传入分片或最终结果事件
     * @param sessionId 本轮会话标识
     * @param question  本轮用户提问
     * @param committed 是否已提交最终回答
     * @return 对应的事件
     */
    private StreamChunk translate(AgentEvent event, String sessionId, String question,
            AtomicBoolean committed) {
        if (event instanceof TextBlockDeltaEvent delta) {
            // 分片可能为 null（模型返回空块），统一成空串，避免前端做 null 判断。
            String text = delta.getDelta() == null ? "" : delta.getDelta();
            return new StreamChunk("delta", Map.of("text", text));
        }
        // 走到这里说明 AgentScope 已完成状态写回，Redis 里是最新上下文。
        AgentResultEvent result = (AgentResultEvent) event;
        String answer = commitAnswer(sessionId, question, result);
        committed.set(true);
        return new StreamChunk("done", Map.of("sessionId", sessionId, "answer", answer));
    }

    /**
     * 把成功轮次写入事实源，并返回本轮完整回答。
     *
     * <p>模型返回空回答按失败处理：不能把空回答落成 SUCCEEDED，
     * 否则冷恢复会拿到一个没有内容的轮次。
     *
     * @param sessionId 本轮会话标识
     * @param question  本轮用户提问
     * @param event     AgentScope 最终结果事件
     * @return 本轮完整回答
     * @throws IllegalStateException 模型没有返回文本回答
     */
    private String commitAnswer(String sessionId, String question, AgentResultEvent event) {
        Msg result = event.getResult();
        String answer = result == null ? null : result.getTextContent();
        if (answer == null || answer.isBlank()) {
            throw new IllegalStateException("模型没有返回文本回答");
        }
        try {
            // 会话行必须先存在：turn.fk_turn_conversation 外键要求 session_id 指向真实会话。
            // 首轮提问时 sessionId 是刚生成的，库里没有对应行，直接插 turn 会外键失败。
            sessionRepository.ensureExists(sessionId, FIXED_USER_ID, titleOf(question));
            turnRepository.insertSucceeded(sessionId, UUID.randomUUID().toString(),
                    FIXED_USER_ID, question, answer);
        } catch (RuntimeException error) {
            // 落库失败只告警：回答已经生成，不能因事实源写入失败而让本轮对话报错。
            // 代价是冷恢复会少这一轮历史，属于可接受的降级。
            LOGGER.warn("成功轮次落库失败，冷恢复将少一轮历史：session={} err={}",
                    sessionId, error.getClass().getSimpleName());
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
