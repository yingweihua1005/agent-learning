package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.agent.AgentContextMessage;
import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.dto.ConversationMessage;
import com.ai.agentlearning.dto.ConversationSessionSummary;
import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;
import com.ai.agentlearning.dto.StreamChunk;
import com.ai.agentlearning.dto.StreamSession;
import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ConversationService;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SynchronousSink;

/**
 * 编排会话、turn 持久化和 AgentScope 流式调用的对话业务实现。
 *
 * <p>一轮流式问答的生命周期被刻意切成两段：
 * <ol>
 *   <li><b>同步前置</b>（{@link #askStream} 返回前）：确定 sessionId、建会话、落 RUNNING 轮次、
 *       恢复 Redis 短期状态。这些步骤失败时响应头尚未发出，Spring 仍能返回 404/400/500，
 *       客户端拿得到真实的 HTTP 语义。</li>
 *   <li><b>流内收口</b>（事件流被订阅后）：模型生成、落 SUCCEEDED、压缩历史。这一段的失败
 *       只能通过 {@code error} 事件告知，因为响应头已经是 200。</li>
 * </ol>
 * 把收尾放在 {@code AgentResultEvent} 上是有依据的：AgentScope 在
 * {@code lambda$doCall$24} 里是 {@code saveStateToSession(...).thenReturn(msg)}，
 * 即 AgentState 写回 Redis 之后才发出该事件，所以此刻压缩历史读到的是最新状态。
 */
@Service
public class ConversationServiceImpl implements ConversationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationServiceImpl.class);

    /** 暂时固定的单用户标识；接入鉴权后应替换为可信的登录用户 ID。 */
    private static final String FIXED_USER_ID = "agent-learning-user";
    /** 单页会话列表最大条数。 */
    private static final int MAX_SESSION_PAGE_SIZE = 100;
    /** 单页问答轮次最大条数。 */
    private static final int MAX_TURN_PAGE_SIZE = 100;

    /** 执行 Agent 调用及短期状态恢复、裁剪和删除。 */
    private final AgentRuntime agentRuntime;
    /** 会话表数据访问层。 */
    private final ConversationSessionRepository sessionRepository;
    /** turn 表数据访问层。 */
    private final TurnRepository turnRepository;
    /** 短期记忆上下文消息数量配置。 */
    private final MemoryProperties memoryProperties;
    /** 用于确保跨 Repository 的多表写入处于同一个数据库事务。 */
    private final TransactionTemplate transactionTemplate;

    /** 使用构造器注入业务实现所需的 Agent、Repository 和事务管理器。 */
    public ConversationServiceImpl(
            AgentRuntime agentRuntime,
            ConversationSessionRepository sessionRepository,
            TurnRepository turnRepository,
            MemoryProperties memoryProperties,
            PlatformTransactionManager transactionManager) {
        this.agentRuntime = agentRuntime;
        this.sessionRepository = sessionRepository;
        this.turnRepository = turnRepository;
        this.memoryProperties = memoryProperties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 以流式方式执行一轮问答。
     *
     * <p>本方法只做同步前置工作并组装事件流，<b>不发起模型调用</b>：返回的 Flux 是冷流，
     * 真正生成发生在 Spring MVC 订阅它的那一刻。这样做是为了让「会话不存在」「建轮次失败」
     * 这类错误仍能以 HTTP 状态码返回，而不是混进已经发出 200 响应头的 SSE 流。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 已确定的 sessionId 与本轮事件流
     */
    @Override
    public StreamSession askStream(QuestionRequest request) {
        String sessionId = normalizeSessionId(request.sessionId());
        boolean newSession = sessionId == null;
        if (newSession) {
            sessionId = UUID.randomUUID().toString();
        }
        // turnId 由服务端生成、每轮唯一；它是 turn 表唯一键的一部分，不是幂等键，
        // 因此客户端重试同一提问会得到新的 turnId 并新增一行（幂等键属于后续改造范围）。
        String turnId = UUID.randomUUID().toString();

        try {
            // 创建新会话（如有需要）和本轮 RUNNING 记录。
            createRunningTurn(newSession, sessionId, turnId, request.question());
            // Redis 中没有短期状态时，使用数据库读取的完整轮次恢复 AgentState。
            agentRuntime.restoreStateIfMissing(
                    FIXED_USER_ID, sessionId, loadRecentAgentContext(sessionId));
        } catch (RuntimeException exception) {
            // 前置失败时响应头还没发出，异常继续上抛由 ApiExceptionHandler 转成 HTTP 错误码；
            // 这里只负责把已经落库的 RUNNING 轮次收口，避免留下永远处理中的孤儿行。
            markTurnFailed(sessionId, turnId, "会话准备失败");
            throw exception;
        }

        return new StreamSession(sessionId, buildChunks(sessionId, turnId, request.question()));
    }

    /**
     * 把 AgentScope 事件流翻译成前端约定的 SSE 事件，并把轮次收口挂在终止信号上。
     *
     * <p>三条终止路径各有归属，不能混：
     * <ul>
     *   <li>正常完成 → 收到 {@code AgentResultEvent}，落 SUCCEEDED 后才发 {@code done}</li>
     *   <li>生成出错 → {@code onErrorResume}，落 FAILED 并清短期状态，发 {@code error}</li>
     *   <li>客户端断开 → {@code doOnCancel}，落 INTERRUPTED；框架此时已通过
     *       {@code onCallCancelled} 保存了 AgentState，所以只补数据库状态，不清 Redis</li>
     * </ul>
     * 三者的数据库更新都带 {@code status = RUNNING} 条件，因此并发到达时只有一个生效，
     * 不会把已完成的终态改回失败。
     *
     * <p><b>收尾动作的顺序是刻意的</b>：落 SUCCEEDED 放在 {@code done} 之前，保证前端收到
     * {@code done} 时这一轮已经在 MySQL 里可查；压缩历史放在 {@code doOnComplete}，
     * 既不拖慢 {@code done} 的下发，又仍在流终止前完成，避免与下一轮请求的
     * 状态读写交错（压缩是 read-modify-write，跨请求交错会造成丢失更新）。
     *
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param question  本轮用户提问
     * @return 前端可直接消费的事件流
     */
    private Flux<StreamChunk> buildChunks(String sessionId, String turnId, String question) {
        return agentRuntime.streamEvents(FIXED_USER_ID, sessionId, question)
                .<StreamChunk>handle((event, sink) -> translate(event, sink, sessionId, turnId))
                .onErrorResume(exception -> {
                    // 模型调用失败：轮次置 FAILED，并清掉 Redis 短期状态，
                    // 让下一轮从 MySQL 已完成轮次重建，避免把半轮脏上下文带给模型。
                    LOGGER.warn("流式生成失败，sessionId={}, turnId={}", sessionId, turnId, exception);
                    markTurnFailed(sessionId, turnId, "模型调用失败");
                    clearAgentState(sessionId);
                    // 只回脱敏文案：原始异常可能含模型服务地址或密钥片段。
                    return Flux.just(new StreamChunk("error", Map.of("message", "生成失败，请稍后重试")));
                })
                .doOnComplete(() -> {
                    // 压缩放在流终止信号上而不是 done 之前：done 只需保证 MySQL 已落库，
                    // 压缩是 Redis 内部裁剪，对客户端不可见，不应拖慢最后一次下发。
                    compactSafely(sessionId);
                })
                .doOnCancel(() -> {
                    // 客户端断开：AgentScope 的 onCallCancelled 已经保存了 AgentState，
                    // 所以这里只把数据库轮次从 RUNNING 收口为 INTERRUPTED，保留 Redis 上下文。
                    // 断开时本轮没有完成，不做压缩：压缩只对已完成的轮次有意义。
                    LOGGER.info("客户端断开流式连接，sessionId={}, turnId={}", sessionId, turnId);
                    markTurnInterrupted(sessionId, turnId, "客户端断开");
                });
    }

    /**
     * 把单个 AgentScope 事件翻译为 SSE 事件；无关事件直接丢弃。
     *
     * <p>只有两类事件需要下发：正文分片和最终结果。{@code AgentStartEvent}、
     * {@code TextBlockStartEvent}、{@code AgentEndEvent} 等对前端没有意义，
     * 在这里过滤掉而不是让前端自己判断，避免协议细节泄漏到 HTTP 层之外。
     *
     * @param event     AgentScope 事件
     * @param sink      下游发射器
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     */
    private void translate(AgentEvent event, SynchronousSink<StreamChunk> sink,
            String sessionId, String turnId) {
        if (event instanceof TextBlockDeltaEvent delta) {
            // 分片可能为 null（模型返回空块），统一成空串，避免前端做 null 判断。
            String text = delta.getDelta() == null ? "" : delta.getDelta();
            sink.next(new StreamChunk("delta", Map.of("text", text)));
            return;
        }
        if (event instanceof AgentResultEvent result) {
            // 走到这里说明 AgentScope 已经完成 saveStateToSession，Redis 里是最新上下文。
            String answer = textOf(result);
            if (answer.isBlank()) {
                // 模型返回空回答按失败处理：不能把空回答落成 SUCCEEDED，
                // 否则历史页会出现一个没有内容的成功轮次。
                throw new IllegalStateException("模型没有返回文本回答");
            }
            // 提交回答失败必须上抛：此时轮次状态不确定，不能对客户端宣称成功。
            // 上抛会被 onErrorResume 接住，轮次被置为 FAILED，客户端收到 error 事件。
            completeTurn(sessionId, turnId, answer);
            sink.next(new StreamChunk("done", Map.of("sessionId", sessionId, "answer", answer)));
        }
        // 其余事件类型不下发。
    }

    /**
     * 压缩短期上下文；失败时清掉 Redis 状态让下一轮从 MySQL 重建，不影响已落库的结果。
     *
     * @param sessionId 本轮会话标识
     */
    private void compactSafely(String sessionId) {
        try {
            agentRuntime.compactHistory(FIXED_USER_ID, sessionId);
        } catch (RuntimeException exception) {
            // 数据库已保存完整轮次；Redis 压缩失败时清除缓存，下轮从 MySQL 恢复即可。
            LOGGER.warn("Redis 短期状态压缩失败，会在下次请求时从 MySQL 恢复，sessionId={}", sessionId, exception);
            clearAgentState(sessionId);
        }
    }

    /** 取出最终结果事件里的文本内容；结果为空时返回空串。 */
    private String textOf(AgentResultEvent event) {
        Msg result = event.getResult();
        return result == null || result.getTextContent() == null ? "" : result.getTextContent();
    }

    /** 查询当前用户最近会话，并限制调用方传入的页大小。 */
    @Override
    public ConversationSessionsResponse listSessions(int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, MAX_SESSION_PAGE_SIZE));
        List<ConversationSessionSummary> sessions = sessionRepository
                .findRecentByUser(FIXED_USER_ID, limit)
                .stream()
                .map(session -> new ConversationSessionSummary(
                        session.getSessionId(),
                        session.getTitle(),
                        toInstant(session.getCreatedAt()),
                        toInstant(session.getUpdatedAt())))
                .toList();
        return new ConversationSessionsResponse(sessions);
    }

    /** 按问答轮次读取历史，并将每行展开为前端兼容的用户和助手消息。 */
    @Override
    public SessionHistoryResponse getHistory(String sessionId, Long beforeTurnId, int requestedLimit) {
        if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        int limit = Math.max(1, Math.min(requestedLimit, MAX_TURN_PAGE_SIZE));
        List<Turn> newestFirst = turnRepository.findHistoryPage(sessionId, beforeTurnId, limit + 1);
        boolean hasOlderTurns = newestFirst.size() > limit;
        if (hasOlderTurns) {
            newestFirst.remove(newestFirst.size() - 1);
        }
        Long nextBeforeTurnId = hasOlderTurns && !newestFirst.isEmpty()
                ? newestFirst.get(newestFirst.size() - 1).getId()
                : null;
        Collections.reverse(newestFirst);

        List<ConversationMessage> messages = new ArrayList<>(newestFirst.size() * 2);
        for (Turn turn : newestFirst) {
            messages.add(new ConversationMessage(
                    turn.getTurnId(), "user", turn.getUserMessage(), toInstant(turn.getCreatedAt())));
            messages.add(new ConversationMessage(
                    turn.getTurnId(), "assistant", turn.getAnswer(), toInstant(turn.getFinishedAt())));
        }
        return new SessionHistoryResponse(sessionId, messages, nextBeforeTurnId);
    }

    /** 删除指定用户的会话和数据库轮次，并清理 Redis 中的短期 AgentState。 */
    @Override
    public void deleteSession(String sessionId) {
        if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        sessionRepository.deleteByUser(FIXED_USER_ID, sessionId);
        clearAgentState(sessionId);
    }

    /** 在一个数据库事务中创建新会话（如有需要）和本轮 RUNNING 记录。 */
    private void createRunningTurn(boolean newSession, String sessionId, String turnId, String question) {
        transactionTemplate.executeWithoutResult(status -> {
            if (newSession) {
                ConversationSession session = new ConversationSession();
                session.setSessionId(sessionId);
                session.setUserId(FIXED_USER_ID);
                session.setTitle(titleFrom(question));
                if (!sessionRepository.save(session)) {
                    throw new IllegalStateException("创建会话失败");
                }
            } else if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
            if (!turnRepository.insertRunning(FIXED_USER_ID, sessionId, turnId, question)) {
                throw new IllegalStateException("创建问答轮次失败");
            }
        });
    }

    /** 在同一数据库事务中提交最终回答并更新会话活跃时间。 */
    private void completeTurn(String sessionId, String turnId, String answer) {
        transactionTemplate.executeWithoutResult(status -> {
            if (!turnRepository.complete(FIXED_USER_ID, sessionId, turnId, answer)) {
                throw new IllegalStateException("找不到处理中轮次，无法提交本轮回复");
            }
            if (!sessionRepository.touch(FIXED_USER_ID, sessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
        });
    }

    /** 读取最近已完成轮次并转换为 AgentScope 所需的用户、助手上下文消息。 */
    private List<AgentContextMessage> loadRecentAgentContext(String sessionId) {
        int maxTurns = Math.max(1, memoryProperties.maxHistoryMessages() / 2);
        List<Turn> newestFirst = turnRepository.findRecentSucceeded(sessionId, maxTurns);
        Collections.reverse(newestFirst);
        List<AgentContextMessage> messages = new ArrayList<>(newestFirst.size() * 2);
        for (Turn turn : newestFirst) {
            messages.add(new AgentContextMessage("USER", turn.getUserMessage()));
            messages.add(new AgentContextMessage("ASSISTANT", turn.getAnswer()));
        }
        return messages;
    }

    /** 将失败的轮次置为 FAILED；更新失败不覆盖最初的业务异常。 */
    private void markTurnFailed(String sessionId, String turnId, String reason) {
        try {
            turnRepository.fail(sessionId, turnId, reason);
        } catch (RuntimeException exception) {
            LOGGER.warn("更新失败轮次状态失败，sessionId={}, turnId={}", sessionId, turnId, exception);
        }
    }

    /** 将客户端断开遗留的轮次置为 INTERRUPTED；更新失败只记日志，不影响断开流程。 */
    private void markTurnInterrupted(String sessionId, String turnId, String reason) {
        try {
            turnRepository.interrupt(sessionId, turnId, reason);
        } catch (RuntimeException exception) {
            LOGGER.warn("更新中断轮次状态失败，sessionId={}, turnId={}", sessionId, turnId, exception);
        }
    }

    /** 清除 AgentState；Redis 暂时不可用时保留原业务异常。 */
    private void clearAgentState(String sessionId) {
        try {
            agentRuntime.clearState(FIXED_USER_ID, sessionId);
        } catch (RuntimeException exception) {
            LOGGER.warn("清除 Redis 短期状态失败，sessionId={}", sessionId, exception);
        }
    }

    /** 使用首个问题生成会话标题，并按数据库字段长度截断。 */
    private String titleFrom(String question) {
        String normalized = question.strip().replaceAll("\\s+", " ");
        return normalized.length() <= 200 ? normalized : normalized.substring(0, 197) + "...";
    }

    /** 将可选的会话 ID 标准化；首次提问时允许不传 ID。 */
    private String normalizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return requireUuid(sessionId);
    }

    /** 校验会话标识格式，并转换为标准 UUID 字符串。 */
    private String requireUuid(String sessionId) {
        try {
            return UUID.fromString(sessionId).toString();
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("sessionId 格式无效");
        }
    }

    /** 按应用时区将数据库本地时间转换为 API 使用的时间戳。 */
    private java.time.Instant toInstant(LocalDateTime time) {
        return time == null ? null : time.atZone(ZoneId.systemDefault()).toInstant();
    }
}
