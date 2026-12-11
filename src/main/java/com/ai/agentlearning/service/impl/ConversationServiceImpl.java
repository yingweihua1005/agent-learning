package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.agent.AgentContextMessage;
import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.concurrency.RedisLockService;
import com.ai.agentlearning.concurrency.SessionLock;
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
import com.ai.agentlearning.exception.SessionBusyException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ConversationService;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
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
 *   <li><b>同步前置</b>（{@link #askStream} 返回前）：确定 sessionId、抢会话锁、幂等检查、
 *       建会话、落 RUNNING 轮次、恢复 Redis 短期状态。这些步骤失败时响应头尚未发出，
 *       Spring 仍能返回 404/400/409/503，客户端拿得到真实的 HTTP 语义。</li>
 *   <li><b>流内收口</b>（事件流被订阅后）：模型生成、落 SUCCEEDED、压缩历史、释放会话锁。
 *       这一段的失败只能通过 {@code error} 事件告知，因为响应头已经是 200。</li>
 * </ol>
 * 把收尾放在 {@code AgentResultEvent} 上是有依据的：AgentScope 在
 * {@code lambda$doCall$24} 里是 {@code saveStateToSession(...).thenReturn(msg)}，
 * 即 AgentState 写回 Redis 之后才发出该事件，所以此刻压缩历史读到的是最新状态。
 *
 * <p><b>并发保护分三层</b>，各自解决不同问题，不能互相替代：
 * <ol>
 *   <li>会话级 Redis 分布式锁（{@link RedisLockService}）——事前防御，让同一 session 的
 *       请求在正常路径上就不重叠，跨 Pod 有效；拿不到锁立即 409，不排队。</li>
 *   <li>{@code requestId} 幂等键 + 数据库唯一索引——重试同一请求不会产生重复轮次，
 *       已成功的重试直接返回原回答。</li>
 *   <li>AgentScope 乐观锁（{@code ConflictPolicy.FAIL}）——最后兜底，只在锁租约过期或
 *       Redis 抖动导致两个请求短暂重叠时才会触发，冲突即 409。</li>
 * </ol>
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
    /** 会话锁键名前缀；与状态存储前缀分开，便于分别设置 TTL 与观测。 */
    private static final String SESSION_LOCK_PREFIX = "agent-learning:lock:session:";

    /** 执行 Agent 调用及短期状态恢复、裁剪和删除。 */
    private final AgentRuntime agentRuntime;
    /** 会话表数据访问层。 */
    private final ConversationSessionRepository sessionRepository;
    /** turn 表数据访问层。 */
    private final TurnRepository turnRepository;
    /** 短期记忆上下文消息数量配置。 */
    private final MemoryProperties memoryProperties;
    /** 会话级分布式锁服务。 */
    private final RedisLockService lockService;
    /** 用于确保跨 Repository 的多表写入处于同一个数据库事务。 */
    private final TransactionTemplate transactionTemplate;

    /** 使用构造器注入业务实现所需的 Agent、Repository、锁服务和事务管理器。 */
    public ConversationServiceImpl(
            AgentRuntime agentRuntime,
            ConversationSessionRepository sessionRepository,
            TurnRepository turnRepository,
            MemoryProperties memoryProperties,
            RedisLockService lockService,
            PlatformTransactionManager transactionManager) {
        this.agentRuntime = agentRuntime;
        this.sessionRepository = sessionRepository;
        this.turnRepository = turnRepository;
        this.memoryProperties = memoryProperties;
        this.lockService = lockService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 以流式方式执行一轮问答。
     *
     * <p>本方法只做同步前置工作并组装事件流，<b>不发起模型调用</b>：返回的 Flux 是冷流，
     * 真正生成发生在 Spring MVC 订阅它的那一刻。这样做是为了让「会话不存在」「建轮次失败」
     * 「锁被占用」这类错误仍能以 HTTP 状态码返回，而不是混进已经发出 200 响应头的 SSE 流。
     *
     * <p>会话锁在同步前置阶段获取，在事件流终止时释放。锁的<b>持有期覆盖整轮</b>，
     * 包括流内的模型调用、落库和压缩——因为这些步骤都会读写同一份 AgentState。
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
        // 因此客户端重试同一提问会得到新的 turnId 并新增一行（幂等键见 requestId）。
        String turnId = UUID.randomUUID().toString();

        // 新会话还没有人可能持锁，但仍然加锁：锁还承担「防止并发首轮同时建会话」的作用。
        // 抢锁失败抛 SessionBusyException（409），由 ApiExceptionHandler 转成 HTTP 状态码。
        SessionLock lock = lockService.tryAcquire(SESSION_LOCK_PREFIX + sessionId, sessionId);
        if (lock == null) {
            throw new SessionBusyException("上一条回答还在生成中，请稍后再试");
        }

        try {
            // 幂等检查必须在锁内做：否则两个相同 requestId 的重试会同时判定「不存在」，
            // 各自插入一行，靠唯一索引兜底虽然不会写坏数据，但会多出一次无效的模型调用。
            Turn replay = findReplayTurn(sessionId, request.requestId());
            if (replay != null) {
                // 命中已完成轮次：直接释放锁，返回原回答，不重复调用模型。
                lock.release();
                return new StreamSession(sessionId, Flux.just(doneChunk(sessionId, replay.getAnswer())));
            }

            // 创建新会话（如有需要）和本轮 RUNNING 记录。
            createRunningTurn(newSession, sessionId, turnId, request.question(), request.requestId());
            // Redis 中没有短期状态时，使用数据库读取的完整轮次恢复 AgentState。
            agentRuntime.restoreStateIfMissing(
                    FIXED_USER_ID, sessionId, loadRecentAgentContext(sessionId));
        } catch (RuntimeException exception) {
            // 前置失败时响应头还没发出，异常继续上抛由 ApiExceptionHandler 转成 HTTP 错误码；
            // 这里负责把已经落库的 RUNNING 轮次收口，并立即释放锁——不能等租约到期。
            markTurnFailed(sessionId, turnId, "会话准备失败");
            lock.release();
            throw exception;
        }

        return new StreamSession(sessionId, buildChunks(sessionId, turnId, request.question(), lock));
    }

    /**
     * 查找同一 session 下相同 requestId 的已完成轮次，用于重试幂等。
     *
     * <p>返回非 null 表示这次请求是重试且上次已成功，直接复用结果。
     *
     * @param sessionId 所属会话标识
     * @param requestId 客户端幂等键；未提供时不做幂等
     * @return 已成功完成的轮次；无幂等键、无匹配或上次未成功时返回 null
     * @throws SessionBusyException 相同 requestId 的轮次仍在处理中
     */
    private Turn findReplayTurn(String sessionId, String requestId) {
        Turn existing = turnRepository.findBySessionAndRequestId(sessionId, requestId);
        if (existing == null) {
            return null;
        }
        if ("SUCCEEDED".equals(existing.getStatus())) {
            LOGGER.info("命中幂等键，直接返回已完成轮次，sessionId={}, requestId={}, turnId={}",
                    sessionId, requestId, existing.getTurnId());
            return existing;
        }
        if ("RUNNING".equals(existing.getStatus())) {
            // 仍在处理：正常情况下持锁者就是它，走到这里的唯一可能是锁租约过期后被重试抢到。
            throw new SessionBusyException("同一请求正在处理中，请稍后再试");
        }
        // FAILED / INTERRUPTED 的行在收口时已把 request_id 置为 NULL，理论上查不到；
        // 这里仍按「允许重试」处理，避免依赖收口路径的实现细节。
        return null;
    }

    /**
     * 把 AgentScope 事件流翻译成前端约定的 SSE 事件，并把轮次收口与锁释放挂在终止信号上。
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
     * 既不拖慢 {@code done} 的下发，又仍在流终止前完成；释放锁放在最外层的 {@code doFinally}，
     * 保证压缩先跑完、锁后释放——顺序反了会让压缩变成无锁的 read-modify-write。
     *
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param question  本轮用户提问
     * @param lock      本轮持有的会话锁
     * @return 前端可直接消费的事件流
     */
    private Flux<StreamChunk> buildChunks(String sessionId, String turnId, String question, SessionLock lock) {
        return agentRuntime.streamEvents(FIXED_USER_ID, sessionId, question)
                .<StreamChunk>handle((event, sink) -> translate(event, sink, sessionId, turnId))
                .onErrorResume(exception -> {
                    // 乐观锁冲突与模型故障必须分开处理：前者是「本次写入被拒绝、可以原样重试」，
                    // 后者是「模型服务出了问题、重试也可能失败」。混成同一句文案，
                    // 调用方无法判断该不该重试，只能盲目退避。
                    if (exception instanceof ConcurrentSessionModificationException) {
                        LOGGER.warn("会话状态发生乐观锁冲突，sessionId={}, turnId={}", sessionId, turnId, exception);
                        markTurnFailed(sessionId, turnId, "会话状态冲突");
                        clearAgentState(sessionId);
                        return Flux.just(new StreamChunk("error",
                                Map.of("message", "会话状态已被其他请求修改，请重试", "retryable", true)));
                    }
                    // 模型调用失败：轮次置 FAILED，并清掉 Redis 短期状态，
                    // 让下一轮从 MySQL 已完成轮次重建，避免把半轮脏上下文带给模型。
                    LOGGER.warn("流式生成失败，sessionId={}, turnId={}", sessionId, turnId, exception);
                    markTurnFailed(sessionId, turnId, "模型调用失败");
                    clearAgentState(sessionId);
                    // 只回脱敏文案：原始异常可能含模型服务地址或密钥片段。
                    return Flux.just(new StreamChunk("error",
                            Map.of("message", "生成失败，请稍后重试", "retryable", false)));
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
                })
                // 锁必须在最外层释放：doFinally 覆盖完成、错误、取消三种终止信号，
                // 且在 doOnComplete / doOnCancel 之后执行，保证压缩与收口都已完成。
                .doFinally(signal -> {
                    LOGGER.debug("释放会话锁，sessionId={}, turnId={}, signal={}", sessionId, turnId, signal);
                    lock.release();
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
            sink.next(doneChunk(sessionId, answer));
        }
        // 其余事件类型不下发。
    }

    /**
     * 构造 {@code done} 事件；正常完成与幂等重放共用同一份格式，前端无需区分来源。
     *
     * @param sessionId 会话标识
     * @param answer    完整回答
     * @return {@code done} 事件
     */
    private StreamChunk doneChunk(String sessionId, String answer) {
        return new StreamChunk("done", Map.of("sessionId", sessionId, "answer", answer));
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

    /**
     * 删除指定用户的会话和数据库轮次，并清理 Redis 中的短期 AgentState。
     *
     * <p>必须加同一把会话锁：否则删除可能与进行中的轮次交错，出现「turn 被外键级联删掉，
     * 但 Redis 里的 AgentState 还在」的组合，下一轮会用一份已失效的上下文回答。
     */
    @Override
    public void deleteSession(String sessionId) {
        SessionLock lock = lockService.tryAcquire(SESSION_LOCK_PREFIX + sessionId, sessionId);
        if (lock == null) {
            throw new SessionBusyException("会话正在回答中，请稍后再删除");
        }
        try {
            if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
            sessionRepository.deleteByUser(FIXED_USER_ID, sessionId);
            clearAgentState(sessionId);
        } finally {
            lock.release();
        }
    }

    /**
     * 在一个数据库事务中创建新会话（如有需要）和本轮 RUNNING 记录。
     *
     * <p>插入撞唯一索引 {@code uk_turn_session_request_id} 时抛 {@link DuplicateKeyException}，
     * 说明有相同 requestId 的轮次在抢锁窗口内被并发插入，交给调用方按「同一请求正在处理」处理。
     *
     * @param newSession 是否为首次提问（需要新建会话）
     * @param sessionId  会话标识
     * @param turnId     轮次标识
     * @param question   用户本轮提问
     * @param requestId  客户端幂等键，可为 null
     */
    private void createRunningTurn(boolean newSession, String sessionId, String turnId,
            String question, String requestId) {
        try {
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
                if (!turnRepository.insertRunning(FIXED_USER_ID, sessionId, turnId, question, requestId)) {
                    throw new IllegalStateException("创建问答轮次失败");
                }
            });
        } catch (DuplicateKeyException exception) {
            // 唯一索引是幂等的最后一道防线：锁内的幂等检查已经查过一次，这里仍冲突
            // 只可能是锁租约过期后另一个请求插入了相同 requestId。
            LOGGER.warn("插入轮次撞幂等唯一索引，sessionId={}, requestId={}", sessionId, requestId);
            throw new SessionBusyException("同一请求正在处理中，请稍后再试");
        }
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
