package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.agent.AgentContextMessage;
import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.agent.ConversationSummary;
import com.ai.agentlearning.agent.RollingSummary;
import com.ai.agentlearning.concurrency.RedisLockService;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.config.ConcurrencyProperties;
import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.dto.ConversationMessage;
import com.ai.agentlearning.dto.ConversationSessionSummary;
import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;
import com.ai.agentlearning.dto.StreamChunk;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.exception.LockUnavailableException;
import com.ai.agentlearning.exception.RequestConflictException;
import com.ai.agentlearning.exception.SessionBusyException;
import com.ai.agentlearning.exception.TokenBudgetExceededException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ConversationService;
import com.ai.agentlearning.service.TurnTransactionService;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import jakarta.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;
import reactor.core.scheduler.Schedulers;

/**
 * 编排会话、turn 持久化和 AgentScope 流式调用的对话业务实现。
 *
 * <p>一轮流式问答的生命周期被刻意切成两段：
 * <ol>
 *   <li><b>同步前置</b>（{@link #askStream} 返回前）：绑定请求键、抢会话锁、幂等检查、
 *       建轮次、标记缓存待提交、恢复 Redis 短期状态。这些步骤失败时响应头尚未发出，
 *       Spring 仍能返回 404/400/409/503，客户端拿得到真实的 HTTP 语义。</li>
 *   <li><b>流内收口</b>（事件流被订阅后）：模型生成、落 SUCCEEDED、压缩历史、释放会话锁。
 *       这一段的失败只能通过 {@code error} 事件告知，因为响应头已经是 200。</li>
 * </ol>
 *
 * <p><b>并发保护分四层</b>，各自解决不同问题，不能互相替代：
 * <ol>
 *   <li>会话级 Redis 分布式锁（{@link RedisLockService}）——事前防御，让同一 session 的
 *       请求在正常路径上就不重叠，跨 Pod 有效；拿不到锁立即 409，不排队。</li>
 *   <li>{@code requestId} 请求键绑定 + 数据库唯一索引——重试同一请求不会产生重复轮次，
 *       已成功的重试直接返回原回答；同键换问题或换会话明确拒绝。</li>
 *   <li>{@code active_turn_id} 轮次栅栏——新轮次接管后，旧轮次即使晚收到模型结果也不能提交。
 *       这是独立于 Redis 的第二道栅栏：租约过期后 Redis 不再可信，数据库仍能拦住旧轮次。</li>
 *   <li>AgentScope 乐观锁（{@code ConflictPolicy.FAIL}）——最后兜底，只在锁租约过期或
 *       Redis 抖动导致两个请求短暂重叠时才会触发，冲突即 409。</li>
 * </ol>
 *
 * <p><b>短期记忆的提交标记</b>：本轮开始写缓存前先在 Redis 打一个「待提交」标记，
 * 只有 MySQL 提交和缓存裁剪都成功才清除。标记仍在说明上一轮没有确认提交成功
 * （进程崩溃、提交失败、客户端断开），下一轮即使 Redis 命中也必须从 MySQL 已完成轮次重建，
 * 避免把半轮脏上下文带给模型。
 *
 * <p><b>标记只在「本轮确认提交成功」时清除</b>，失败与取消一律保留：AgentScope 的
 * {@code saveStateAfterCallFailure} 在调用失败时<b>仍会</b>执行 {@code saveStateToSession}，
 * 把已追加本轮提问的半轮状态写进 Redis（E2E 实测：token 准入拒绝后版本号递增、
 * context 末尾留下没有回答的 USER 消息）。因此「模型是否被调用」「是否观察到事件」都不能作为
 * 「Redis 是否被写脏」的判据，标记必须留给下一轮从 MySQL 重建。
 *
 * <p><b>重建路径必须再裁剪一次</b>（见 {@code askStream} 中 {@code restoreState} 之后的
 * {@code compactHistory}）：重建按消息条数从 MySQL 取数，不受 token 预算约束，
 * 产物可能直接超出 {@code max-history-tokens}；不裁剪就会形成
 * 「拒绝 → 重建 → 更大 → 再拒绝」的自我强化。这才是解除死循环的真正修复点。
 *
 * <p><b>事务边界不在本类</b>：需要多表原子性的写操作放在 {@link TurnTransactionService}
 * 的实现类里用 {@code @Transactional} 声明。本类注入该接口并通过代理调用，
 * 而不是自己开事务——同类内部调用绕过 AOP 代理，注解会静默失效。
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
    /** 短期记忆待提交标记键名前缀；每个会话只留一个标记。 */
    private static final String STATE_DIRTY_PREFIX = "agent-learning:state-dirty:";

    /** 执行 Agent 调用及短期状态恢复、裁剪和删除。 */
    @Resource
    private AgentRuntime agentRuntime;
    /** 对已完成轮次生成滚动摘要。 */
    @Resource
    private RollingSummary rollingSummary;
    /** 会话表数据访问层。 */
    @Resource
    private ConversationSessionRepository sessionRepository;
    /** turn 表数据访问层。 */
    @Resource
    private TurnRepository turnRepository;
    /** 短期记忆上下文消息数量配置。 */
    @Resource
    private MemoryProperties memoryProperties;
    /** 生成时限、心跳间隔与锁租约配置。 */
    @Resource
    private ConcurrencyProperties concurrencyProperties;
    /** 会话级分布式锁服务。 */
    @Resource
    private RedisLockService lockService;
    /** 跨表写入的事务边界；注入接口由代理调用，自身标注 {@code @Transactional} 不生效。 */
    @Resource
    private TurnTransactionService turnTransactionService;

    /**
     * 以流式方式执行一轮问答。
     *
     * <p>本方法只做同步前置工作并组装事件流，<b>不发起模型调用</b>：返回的 Flux 是冷流，
     * 真正生成发生在 Spring MVC 订阅它的那一刻。这样做是为了让「会话不存在」「建轮次失败」
     * 「锁被占用」这类错误仍能以 HTTP 状态码返回，而不是混进已经发出 200 响应头的 SSE 流。
     *
     * <p>请求键绑定在抢锁<b>之前</b>完成：首帧丢失时客户端没有 sessionId，
     * 但凭同一个 requestId 仍能找回第一次创建的会话。
     *
     * <p>会话锁在同步前置阶段获取，在事件流终止时释放。锁的<b>持有期覆盖整轮</b>，
     * 包括流内的模型调用、落库和压缩——因为这些步骤都会读写同一份 AgentState。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 本轮事件流；首元素是带 sessionId 的 {@code start} 事件，订阅后才会发起模型调用
     */
    @Override
    public Flux<StreamChunk> askStream(QuestionRequest request) {
        // 绑定请求键并找回或创建会话。绑定先于抢锁：即使本轮因锁忙被拒绝，
        // 重试时也能凭同一个 requestId 找回同一个会话。
        String sessionId = turnTransactionService.resolveSession(
                FIXED_USER_ID, normalizeSessionId(request.sessionId()), request.requestId(), request.question());
        // turnId 由服务端生成、每轮唯一；它是 turn 表唯一键的一部分，不是请求键，
        // 因此客户端重试同一提问会得到新的 turnId 并新增一行（请求键见 requestId）。
        String turnId = UUID.randomUUID().toString();

        // 新会话还没有人可能持锁，但仍然加锁：锁还承担「防止并发首轮同时建会话」的作用。
        // 抢锁失败抛 SessionBusyException（409），由 ApiExceptionHandler 转成 HTTP 状态码。
        SessionLock lock = lockService.tryAcquire(SESSION_LOCK_PREFIX + sessionId, sessionId);
        if (lock == null) {
            throw new SessionBusyException("上一条回答还在生成中，请稍后再试");
        }

        boolean running = false;
        ConversationSummary summary;
        try {
            // 绑定到抢锁之间会话可能被删除；进入临界区后必须再确认一次。
            if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
            // 幂等检查必须在锁内做：否则两个相同 requestId 的重试会同时判定「不存在」，
            // 各自插入一行，靠唯一索引兜底虽然不会写坏数据，但会多出一次无效的模型调用。
            Turn replay = findReplayTurn(sessionId, request);
            if (replay != null) {
                // 命中已完成轮次：直接释放锁，返回原回答，不重复调用模型。
                lock.release();
                return Flux.just(startChunk(sessionId), doneChunk(sessionId, replay.getAnswer()));
            }

            // 登记本轮为会话当前认可的执行者并落 RUNNING 记录；两步在同一事务内。
            createRunningTurn(sessionId, turnId, request.question(), request.requestId(), lock);
            running = true;

            // 先标记待提交，再允许 AgentScope 写缓存。原标记仍在表示上轮未确认成功，
            // 即使缓存命中也要从 MySQL 恢复，只把 SUCCEEDED 轮次带给模型。
            boolean rebuild = lock.beginStateWrite(dirtyKey(sessionId), dirtyTtl());
            summary = sessionRepository.loadSummary(FIXED_USER_ID, sessionId);
            restoreRecentState(sessionId, rebuild, summary);
        } catch (RuntimeException exception) {
            // 前置失败时响应头还没发出，异常继续上抛由 ApiExceptionHandler 转成 HTTP 错误码；
            // 这里负责把已经落库的 RUNNING 轮次收口，并立即释放锁——不能等租约到期。
            try {
                if (running) {
                    markTurnFailed(sessionId, turnId, "会话准备失败");
                }
            } finally {
                lock.release();
            }
            throw exception;
        }

        return Flux.concat(
                Flux.just(startChunk(sessionId)),
                buildChunks(sessionId, turnId, request.question(), summary, lock));
    }

    /**
     * 查找同一 session 下相同 requestId 的已完成轮次，用于重试幂等。
     *
     * <p>返回非 null 表示这次请求是重试且上次已成功，直接复用结果。
     * 同键换了提问时抛 {@link RequestConflictException}：不能把无关问题的答案回放给客户端。
     *
     * @param sessionId 所属会话标识
     * @param request   提问请求
     * @return 已成功完成的轮次；无请求键、无匹配或上次未成功时返回 null
     * @throws SessionBusyException     相同 requestId 的轮次仍在处理中
     * @throws RequestConflictException 相同 requestId 已绑定其他提问
     */
    private Turn findReplayTurn(String sessionId, QuestionRequest request) {
        Turn existing = turnRepository.findBySessionAndRequestId(sessionId, request.requestId());
        if (existing == null) {
            return null;
        }
        if (!request.question().equals(existing.getUserMessage())) {
            throw new RequestConflictException("该 requestId 已绑定其他提问，请使用新的 requestId");
        }
        if ("SUCCEEDED".equals(existing.getStatus())) {
            LOGGER.info("命中请求键，直接返回已完成轮次，sessionId={}, requestId={}, turnId={}",
                    sessionId, request.requestId(), existing.getTurnId());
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
     *   <li>生成出错/超时/失锁 → {@code onErrorResume}，落 FAILED 并发 {@code error}</li>
     *   <li>客户端断开 → {@code doOnCancel}，落 INTERRUPTED；框架此时已通过
     *       {@code onCallCancelled} 保存了 AgentState，所以只补数据库状态</li>
     * </ul>
     * 三者的数据库更新都带 {@code status = RUNNING} 条件，因此并发到达时只有一个生效，
     * 不会把已完成的终态改回失败。
     *
     * <p><b>总计时器独立于分片</b>：{@code takeUntilOther} 的截止信号不随分片重置，
     * 模型持续输出也不能无限延长本轮，锁因此不会被无限续期。
     *
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param question  本轮用户提问
     * @param previousSummary 已持久化的会话摘要检查点
     * @param lock      本轮持有的会话锁
     * @return 前端可直接消费的事件流
     */
    private Flux<StreamChunk> buildChunks(String sessionId, String turnId, String question,
            ConversationSummary previousSummary, SessionLock lock) {
        AtomicBoolean committed = new AtomicBoolean();
        Mono<Void> deadline = Mono.delay(concurrencyProperties.generationTimeout())
                .then(Mono.error(new TimeoutException("模型生成超时")));
        Mono<Void> leaseLost = lock.onLost()
                .then(Mono.error(new SessionBusyException("本轮已失去会话锁，请重试")));

        Flux<StreamChunk> answer = Mono.defer(() ->
                        rollingSummary.refresh(FIXED_USER_ID, sessionId, turnId, previousSummary, lock))
                .publishOn(Schedulers.boundedElastic())
                .flatMapMany(summary -> {
                    if (!lock.isOwner()) {
                        return Flux.error(new SessionBusyException("本轮已失去会话锁，请重试"));
                    }
                    if (summary.throughTurnId() != previousSummary.throughTurnId()) {
                        restoreRecentState(sessionId, true, summary);
                    }
                    return agentRuntime.streamEvents(FIXED_USER_ID, sessionId, question, summary.text());
                })
                .takeUntilOther(Mono.firstWithSignal(deadline, leaseLost))
                // 收尾要做 JDBC 与 Redis，必须离开事件线程；预取 1 个避免背压堆积。
                .publishOn(Schedulers.boundedElastic(), 1)
                .<StreamChunk>handle((event, sink) -> translate(event, sink, sessionId, turnId, lock, committed))
                .concatWith(Mono.defer(() -> committed.get() ? Mono.empty()
                        : Mono.error(new IllegalStateException("模型事件流结束但没有最终结果"))))
                .onErrorResume(exception -> Flux.just(failureChunk(sessionId, turnId, exception)));

        return withHeartbeat(answer)
                .doOnCancel(() -> {
                    // 客户端断开：AgentScope 的 onCallCancelled 已经保存了 AgentState，
                    // 所以这里只把数据库轮次从 RUNNING 收口为 INTERRUPTED，保留 Redis 上下文。
                    // 断开时本轮没有完成，不做压缩：压缩只对已完成的轮次有意义。
                    LOGGER.info("客户端断开流式连接，sessionId={}, turnId={}", sessionId, turnId);
                    markTurnInterrupted(sessionId, turnId, "客户端断开");
                })
                // 锁必须在最外层释放：doFinally 覆盖完成、错误、取消三种终止信号。
                // 这里【不】清除待提交标记：AgentScope 的 saveStateAfterCallFailure 在调用失败时
                // 仍会执行 saveStateToSession，把已追加本轮提问的半轮状态写进 Redis（实测版本号递增、
                // context 末尾留下没有回答的 USER 消息）。因此「有没有观察到事件」不能作为
                // 「Redis 是否被写脏」的判据，token 准入拒绝同样会污染状态，必须留给下一轮重建。
                .doFinally(signal -> {
                    LOGGER.debug("释放会话锁，sessionId={}, turnId={}, signal={}", sessionId, turnId, signal);
                    lock.release();
                });
    }

    /**
     * 正文流期间定时发送 SSE 注释帧，让 Servlet 可以借写出失败发现空闲连接已经断开。
     *
     * <p>心跳在第一个 {@code done} 或 {@code error} 时停止；客户端慢时允许丢心跳，
     * 不能丢模型正文，因此对心跳用 {@code onBackpressureDrop}。
     *
     * @param answer 正文事件流
     * @return 合并心跳后的事件流
     */
    private Flux<StreamChunk> withHeartbeat(Flux<StreamChunk> answer) {
        Flux<StreamChunk> heartbeat = Flux.interval(concurrencyProperties.heartbeatInterval())
                .onBackpressureDrop()
                .map(tick -> new StreamChunk("heartbeat", Map.of()));
        return Flux.merge(answer, heartbeat)
                .takeUntil(chunk -> "done".equals(chunk.event()) || "error".equals(chunk.event()));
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
     * @param lock      本轮持有的会话锁
     * @param committed 是否已提交最终回答
     */
    private void translate(AgentEvent event, SynchronousSink<StreamChunk> sink,
            String sessionId, String turnId, SessionLock lock, AtomicBoolean committed) {
        if (event instanceof TextBlockDeltaEvent delta) {
            // 分片可能为 null（模型返回空块），统一成空串，避免前端做 null 判断。
            String text = delta.getDelta() == null ? "" : delta.getDelta();
            sink.next(new StreamChunk("delta", Map.of("text", text)));
            return;
        }
        if (event instanceof AgentResultEvent result) {
            // 走到这里说明 AgentScope 已经完成 saveStateToSession，Redis 里是最新上下文。
            String answer = commitAnswer(sessionId, turnId, result, lock);
            committed.set(true);
            sink.next(doneChunk(sessionId, answer));
            sink.complete();
        }
        // 其余事件类型不下发。
    }

    /**
     * 先确认租约，再提交数据库；短期记忆只有在数据库提交和裁剪都成功后才标记为可复用。
     *
     * <p>短期记忆失败不能推翻已经提交的回答：保留待提交标记，让下一轮按 MySQL 重建；
     * 绝不因为 CAS 冲突删除别人刚写入的版本。
     *
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param event     AgentScope 最终结果事件
     * @param lock      本轮持有的会话锁
     * @return 本轮完整回答
     */
    private String commitAnswer(String sessionId, String turnId, AgentResultEvent event, SessionLock lock) {
        Msg result = event.getResult();
        String answer = result == null ? null : result.getTextContent();
        if (answer == null || answer.isBlank()) {
            // 模型返回空回答按失败处理：不能把空回答落成 SUCCEEDED，
            // 否则历史页会出现一个没有内容的成功轮次。
            throw new IllegalStateException("模型没有返回文本回答");
        }
        // 提交前再确认真实租约：续期通知是异步的，可能在租约过期之后才送达。
        if (!lock.isOwner()) {
            throw new SessionBusyException("本轮已失去会话锁，请重试");
        }
        // 提交失败必须上抛：此时轮次状态不确定，不能对客户端宣称成功。
        completeTurn(sessionId, turnId, answer, lock);
        try {
            if (lock.isOwner()) {
                agentRuntime.compactHistory(FIXED_USER_ID, sessionId);
                // 只有数据库提交和裁剪都成功，才把短期记忆标记为可复用。
                lock.finishStateWrite(dirtyKey(sessionId));
            }
        } catch (RuntimeException exception) {
            // 回答已经落库，缓存失败不能推翻它；标记留给下一轮按 MySQL 重建。
            LOGGER.warn("已提交回答，短期记忆将在下轮重建，sessionId={}, turnId={}", sessionId, turnId, exception);
        }
        return answer;
    }

    /**
     * 将生成、版本及超时错误转成稳定的 SSE 文案；待提交标记留给下一轮恢复，避免误删新版本。
     *
     * <p>冲突、超时与锁不可用都属于「换原键重试可能成功」，模型故障则重试也可能失败，
     * 因此通过 {@code retryable} 明确区分，调用方不必盲目退避。
     *
     * @param sessionId 本轮会话标识
     * @param turnId    本轮轮次标识
     * @param error     流内错误
     * @return {@code error} 事件
     */
    private StreamChunk failureChunk(String sessionId, String turnId, Throwable error) {
        boolean conflict = error instanceof ConcurrentSessionModificationException
                || error instanceof SessionBusyException;
        boolean timedOut = error instanceof TimeoutException;
        boolean unavailable = error instanceof LockUnavailableException;
        boolean tokenExceeded = error instanceof TokenBudgetExceededException;
        String reason = tokenExceeded ? error.getMessage()
                : conflict ? "会话状态已变化，请重试"
                : timedOut ? "生成超时，请重试"
                : unavailable ? "会话服务暂时不可用，请稍后重试"
                : "生成失败，请稍后重试";
        LOGGER.warn("流式轮次失败，sessionId={}, turnId={}, type={}",
                sessionId, turnId, error.getClass().getSimpleName());
        markTurnFailed(sessionId, turnId, reason);
        // 只回脱敏文案：原始异常可能含模型服务地址或密钥片段。
        // token 超限是确定性的——同一输入重试必然再次超限，因此 retryable=false，
        // 引导用户精简输入或开新会话，而不是盲目重试。
        return new StreamChunk("error",
                Map.of("message", reason, "retryable", conflict || timedOut || unavailable));
    }

    /**
     * 构造 {@code start} 事件；它是流的第一个元素，用于尽早把 sessionId 交给前端。
     *
     * <p>放在业务层而不是 Controller 拼装：事件序列（start → delta → done/error）是业务协议，
     * 正常生成与幂等重放两条路径都要发 start，由业务层统一产出可避免两条路径不一致。
     *
     * @param sessionId 会话标识
     * @return {@code start} 事件
     */
    private StreamChunk startChunk(String sessionId) {
        return new StreamChunk("start", Map.of("sessionId", sessionId));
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

    /** 每个会话只留一个待提交标记；过期时间覆盖状态空闲期及本轮可能持锁的时间。 */
    private static String dirtyKey(String sessionId) {
        return STATE_DIRTY_PREFIX + sessionId;
    }

    /** 待提交标记的存活时长：覆盖状态空闲期与本轮持锁窗口，避免标记提前消失。 */
    private Duration dirtyTtl() {
        return memoryProperties.stateTtl()
                .plus(concurrencyProperties.sessionLockMaxHold())
                .plus(concurrencyProperties.sessionLockTtl());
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
     * 委托事务服务登记执行者并插入 RUNNING 轮次，并捕获唯一索引冲突。
     *
     * <p>捕获必须放在事务边界<b>之外</b>：{@code DuplicateKeyException} 抛出时事务已被标记
     * 回滚，在事务方法内部 catch 会让异常不再上抛、事务反而继续提交。事务方法本身
     * 不处理该异常，由本方法接住后转成 409 语义的 {@link SessionBusyException}。
     *
     * @param sessionId 会话标识
     * @param turnId    轮次标识
     * @param question  用户本轮提问
     * @param requestId 客户端请求键，可为 null
     * @param lock      本轮持有的会话锁
     */
    private void createRunningTurn(String sessionId, String turnId,
            String question, String requestId, SessionLock lock) {
        try {
            turnTransactionService.createRunningTurn(
                    FIXED_USER_ID, sessionId, turnId, question, requestId, lock);
        } catch (DuplicateKeyException exception) {
            // 唯一索引是幂等的最后一道防线：锁内的幂等检查已经查过一次，这里仍冲突
            // 只可能是锁租约过期后另一个请求插入了相同 requestId。
            LOGGER.warn("插入轮次撞请求键唯一索引，sessionId={}, requestId={}", sessionId, requestId);
            throw new SessionBusyException("同一请求正在处理中，请稍后再试");
        }
    }

    /**
     * 委托事务服务在同一数据库事务中校验执行者、提交最终回答并更新会话活跃时间。
     *
     * @param sessionId 会话标识
     * @param turnId    轮次标识
     * @param answer    本轮完整回答
     * @param lock      本轮持有的会话锁
     */
    private void completeTurn(String sessionId, String turnId, String answer, SessionLock lock) {
        turnTransactionService.completeTurn(FIXED_USER_ID, sessionId, turnId, answer, lock);
    }

    /** 把原文快照限制在摘要覆盖游标之后。摘要正文由推理中间件单独注入。 */
    private void restoreRecentState(String sessionId, boolean rebuild, ConversationSummary summary) {
        agentRuntime.restoreState(FIXED_USER_ID, sessionId, rebuild,
                () -> loadRecentAgentContext(sessionId, summary.throughTurnId()));
        agentRuntime.compactHistory(FIXED_USER_ID, sessionId);
    }

    /** 读取最近已完成轮次并转换为 AgentScope 所需的用户、助手上下文消息。 */
    private List<AgentContextMessage> loadRecentAgentContext(String sessionId, long afterTurnId) {
        int maxTurns = Math.max(1, memoryProperties.maxHistoryMessages() / 2);
        List<Turn> newestFirst = turnRepository.findRecentSucceeded(sessionId, afterTurnId, maxTurns);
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
