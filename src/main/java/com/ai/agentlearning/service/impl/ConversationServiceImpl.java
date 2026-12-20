package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.memory.MemoryRun;
import com.ai.agentlearning.knowledge.KnowledgeFallback;
import com.ai.agentlearning.observability.AttemptDiagnostic;
import com.ai.agentlearning.observability.DiagnosticSettings;
import com.ai.agentlearning.observability.DiagnosticWriter;
import com.ai.agentlearning.observability.TurnTrace;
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
import com.ai.agentlearning.entity.TurnExecution;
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
 *   <li><b>同步前置</b>（{@link #askStream} 返回前）：查询请求键、抢会话锁、幂等复核、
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
 *   <li>{@code active_turn_id + active_attempt_no} 执行版本校验——新轮次接管后，旧轮次即使晚收到模型结果也不能提交。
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

    @Resource private DiagnosticSettings diagnosticSettings;
    @Resource private DiagnosticWriter diagnosticWriter;

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationServiceImpl.class);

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
     * <p>成功重放直接使用数据库答案。首次提问的候选会话只在轮次事务内创建。
     */
    @Override
    public Flux<StreamChunk> askStream(String userId, QuestionRequest input) {
        var trace = diagnosticSettings.start(userId);
        var root = trace == null ? TurnTrace.OFF : trace.root;
        var lookup = root.child("IDEMPOTENCY", "幂等检查");
        QuestionRequest request = new QuestionRequest(normalizeSessionId(input.sessionId()),
                input.question(), input.requestId());
        Turn existing = turnTransactionService.lookup(userId, request);
        lookup.attr("existing", existing != null).end("SUCCESS");
        if (existing != null && "SUCCEEDED".equals(existing.getStatus())) {
            return replay(existing);
        }
        if (existing != null && "RUNNING".equals(existing.getStatus())) {
            throw new SessionBusyException("同一请求正在处理中，请稍后再试");
        }
        boolean create = existing == null && request.sessionId() == null;
        String sessionId = create ? UUID.randomUUID().toString()
                : existing != null ? existing.getSessionId() : request.sessionId();
        var acquire = root.child("SESSION_LOCK","获取会话锁");
        SessionLock lock = lockService.tryAcquire(SESSION_LOCK_PREFIX + sessionId, sessionId);
        if (lock == null) {
            throw new SessionBusyException("上一条回答还在生成中，请稍后再试");
        }
        acquire.end("SUCCESS");
        var begin = root.child("TURN_BEGIN","受理提问");
        TurnExecution execution;
        try {
            var admission = turnTransactionService.begin(userId, sessionId, create, request, lock);
            if (admission.answer() != null) {
                lock.release();
                return Flux.just(startChunk(admission.execution(), true), doneChunk(sessionId, admission.answer()));
            }
            execution = admission.execution();
            begin.attr("attempt",execution.attemptNo()).attr("newSession",create).end("SUCCESS");
        } catch (DuplicateKeyException conflict) {
            // 事务代理已经回滚候选会话。只处理用户请求键碰撞，其他唯一键错误不能掩盖。
            lock.release();
            String detail = conflict.getMostSpecificCause().getMessage();
            if (detail == null || !detail.contains("uk_turn_user_request")) {
                throw conflict;
            }
            Turn winner = turnTransactionService.lookup(userId, request);
            if (winner != null && "SUCCEEDED".equals(winner.getStatus())) {
                return replay(winner);
            }
            throw new SessionBusyException("同一请求正在处理中，请稍后再试");
        } catch (RuntimeException error) {
            lock.release();
            throw error;
        }
        var diagnostic = new AttemptDiagnostic(trace,diagnosticWriter,userId,execution);
        var prepare = root.child("PREPARE","准备会话");
        try {
            boolean rebuild = lock.beginStateWrite(dirtyKey(sessionId), dirtyTtl());
            ConversationSummary summary = sessionRepository.loadSummary(userId, sessionId);
            restoreRecentState(userId, sessionId, rebuild, summary, lock, prepare);
            prepare.end("SUCCESS");
            return buildChunks(userId, execution, request.question(), summary, lock, diagnostic);
        } catch (RuntimeException error) {
            prepare.error(error);
            abort(userId, execution, false, "会话准备失败", diagnostic, "PREPARE_FAILED");
            release(lock, diagnostic);
            throw error;
        }
    }

    private Flux<StreamChunk> replay(Turn row) {
        return Flux.just(startChunk(TurnExecution.of(row), true), doneChunk(row.getSessionId(), row.getAnswer()));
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
     * @param execution 当前轮次与执行版本
     * @param question  本轮用户提问
     * @param previousSummary 已持久化的会话摘要检查点
     * @param lock      本轮持有的会话锁
     * @return 前端可直接消费的事件流
     */
    private Flux<StreamChunk> buildChunks(String userId, TurnExecution execution, String question,
            ConversationSummary previousSummary, SessionLock lock, AttemptDiagnostic diagnostic) {
        String sessionId = execution.sessionId();
        MemoryRun run = new MemoryRun(userId, question, execution.turnId(), execution.attemptNo());
        run.diagnostic = diagnostic.root();
        AtomicBoolean committed = new AtomicBoolean();
        Mono<Void> deadline = Mono.delay(concurrencyProperties.generationTimeout())
                .then(Mono.error(new TimeoutException("模型生成超时")));
        Mono<Void> leaseLost = lock.onLost()
                .then(Mono.error(new SessionBusyException("本轮已失去会话锁，请重试")));

        Flux<StreamChunk> answer = Mono.defer(() ->
                        rollingSummary.refresh(userId, execution, previousSummary, lock)
                                .contextWrite(ctx -> ctx.put(TurnTrace.Node.class, diagnostic.root())))
                .publishOn(Schedulers.boundedElastic())
                .flatMapMany(summary -> {
                    if (!lock.isOwner()) {
                        return Flux.error(new SessionBusyException("本轮已失去会话锁，请重试"));
                    }
                    if (summary.throughTurnId() != previousSummary.throughTurnId()) {
                        restoreRecentState(userId, sessionId, true, summary, lock, diagnostic.root());
                    }
                    return agentRuntime.streamEvents(userId, sessionId, question, summary.text(), run);
                })
                .takeUntilOther(Mono.firstWithSignal(deadline, leaseLost))
                // 收尾要做 JDBC 与 Redis，必须离开事件线程；预取 1 个避免背压堆积。
                .publishOn(Schedulers.boundedElastic(), 1)
                .<StreamChunk>handle((event, sink) -> translate(run, event, sink, execution, lock, committed, diagnostic))
                .concatWith(Mono.defer(() -> committed.get() ? Mono.empty()
                        : Mono.error(new IllegalStateException("模型事件流结束但没有最终结果"))))
                .onErrorResume(exception -> Flux.just(failureChunk(userId, execution, exception, diagnostic)));

        return Flux.concat(Flux.just(startChunk(execution, false)), withHeartbeat(answer))
                .doOnCancel(() -> {
                    // 客户端断开：AgentScope 的 onCallCancelled 已经保存了 AgentState，
                    // 所以这里只把数据库轮次从 RUNNING 收口为 INTERRUPTED，保留 Redis 上下文。
                    // 断开时本轮没有完成，不做压缩：压缩只对已完成的轮次有意义。
                    LOGGER.info("客户端断开流式连接，sessionId={}, turnId={}", sessionId, execution.turnId());
                    abort(userId, execution, true, "客户端断开", diagnostic, "CLIENT_DISCONNECTED");
                })
                // 锁必须在最外层释放：doFinally 覆盖完成、错误、取消三种终止信号。
                // 这里【不】清除待提交标记：AgentScope 的 saveStateAfterCallFailure 在调用失败时
                // 仍会执行 saveStateToSession，把已追加本轮提问的半轮状态写进 Redis（实测版本号递增、
                // context 末尾留下没有回答的 USER 消息）。因此「有没有观察到事件」不能作为
                // 「Redis 是否被写脏」的判据，token 准入拒绝同样会污染状态，必须留给下一轮重建。
                .doFinally(signal -> {
                    LOGGER.debug("释放会话锁，sessionId={}, turnId={}, signal={}", sessionId, execution.turnId(), signal);
                    release(lock, diagnostic);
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
     * @param execution 当前轮次与执行版本
     * @param lock      本轮持有的会话锁
     * @param committed 是否已提交最终回答
     */
    private void translate(MemoryRun run, AgentEvent event, SynchronousSink<StreamChunk> sink,
            TurnExecution execution, SessionLock lock, AtomicBoolean committed, AttemptDiagnostic diagnostic) {
        if (event instanceof TextBlockDeltaEvent delta) {
            // 分片可能为 null（模型返回空块），统一成空串，避免前端做 null 判断。
            String text = delta.getDelta() == null ? "" : delta.getDelta();
            if (!text.isBlank()) diagnostic.firstText();
            sink.next(new StreamChunk("delta", Map.of("text", text)));
            return;
        }
        if (event instanceof AgentResultEvent result) {
            // 正常结果已由 AgentScope 保存状态。前置检索直接降级的情况由 commitAnswer 单独处理。
            String answer = commitAnswer(run, execution, result, lock);
            committed.set(true);
            diagnostic.confirmed("SUCCEEDED", null);
            sink.next(doneChunk(execution.sessionId(), answer));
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
     * @param execution 当前轮次与执行版本
     * @param event     AgentScope 最终结果事件
     * @param lock      本轮持有的会话锁
     * @return 本轮完整回答
     */
    private String commitAnswer(MemoryRun run, TurnExecution execution, AgentResultEvent event, SessionLock lock) {
        String sessionId = execution.sessionId();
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
        String userId = run.user;
        var commit = run.diagnostic.child("TURN_COMMIT","提交回答");
        try {
            turnTransactionService.completeTurn(userId, execution, answer, lock, run);
            commit.end("SUCCESS");
        } catch (RuntimeException e) {
            commit.error(e);
            throw e;
        }
        // 没有经过 AgentScope 的直接答复只落 MySQL。保留待提交标记，下轮从完整历史重建 Redis。
        var confirm = run.diagnostic.child("STATE_CONFIRM","确认短期记忆");
        if (event instanceof KnowledgeFallback) {
            run.diagnostic.child("RAG_FALLBACK","纯政策问题直接兜底").end("DEGRADED");
            confirm.attr("reason","FALLBACK_REBUILD").end("SKIPPED");
            return answer;
        }
        try {
            if (lock.isOwner()) {
                agentRuntime.compactHistory(userId, sessionId, lock, confirm);
                // 只有数据库提交和裁剪都成功，才把短期记忆标记为可复用。
                lock.finishStateWrite(dirtyKey(sessionId));
                confirm.end("SUCCESS");
            } else {
                confirm.attr("reason","LOCK_LOST").end("DEGRADED");
            }
        } catch (RuntimeException exception) {
            confirm.attr("reason","CACHE_REBUILD").end("DEGRADED");
            // 回答已经落库，缓存失败不能推翻它；标记留给下一轮按 MySQL 重建。
            LOGGER.warn("已提交回答，短期记忆将在下轮重建，sessionId={}, turnId={}", sessionId, execution.turnId(), exception);
        }
        return answer;
    }

    /**
     * 将生成、版本及超时错误转成稳定的 SSE 文案；待提交标记留给下一轮恢复，避免误删新版本。
     *
     * <p>冲突、超时与锁不可用都属于「换原键重试可能成功」，模型故障则重试也可能失败，
     * 因此通过 {@code retryable} 明确区分，调用方不必盲目退避。
     *
     * @param execution 当前轮次与执行版本
     * @param error     流内错误
     * @return {@code error} 事件
     */
    private StreamChunk failureChunk(String userId, TurnExecution execution, Throwable error, AttemptDiagnostic diagnostic) {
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
                execution.sessionId(), execution.turnId(), error.getClass().getSimpleName());
        String code = tokenExceeded ? "TOKEN_LIMIT" : conflict ? "STATE_CONFLICT" : timedOut ? "TIMEOUT"
                : unavailable ? "LOCK_UNAVAILABLE" : "GENERATION_FAILED";
        diagnostic.root().child("ERROR","执行异常").attr("reason",code).error(error);
        abort(userId, execution, false, reason, diagnostic, code);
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
    private StreamChunk startChunk(TurnExecution execution, boolean replayed) {
        return new StreamChunk("start", Map.of("sessionId", execution.sessionId(), "turnId", execution.turnId(),
                "attemptNo", execution.attemptNo(), "replayed", replayed));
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
    public ConversationSessionsResponse listSessions(String userId, int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, MAX_SESSION_PAGE_SIZE));
        List<ConversationSessionSummary> sessions = sessionRepository
                .findRecentByUser(userId, limit)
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
    public SessionHistoryResponse getHistory(String userId, String sessionId, Long beforeTurnId, int requestedLimit) {
        if (!sessionRepository.existsByUser(userId, sessionId)) {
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
                    turn.getTurnId(), turn.getAttemptNo(), "user", turn.getUserMessage(), toInstant(turn.getCreatedAt())));
            messages.add(new ConversationMessage(
                    turn.getTurnId(), turn.getAttemptNo(), "assistant", turn.getAnswer(), toInstant(turn.getFinishedAt())));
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
    public void deleteSession(String userId, String sessionId) {
        if (!sessionRepository.existsByUser(userId, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        SessionLock lock = lockService.tryAcquire(SESSION_LOCK_PREFIX + sessionId, sessionId);
        if (lock == null) {
            throw new SessionBusyException("会话正在回答中，请稍后再删除");
        }
        try {
            turnTransactionService.delete(userId, sessionId, lock);
            clearAgentState(userId, sessionId);
        } finally {
            lock.release();
        }
    }

    /** 把原文快照限制在摘要覆盖游标之后。摘要正文由推理中间件单独注入。 */
    private void restoreRecentState(String userId, String sessionId, boolean rebuild, ConversationSummary summary, SessionLock lock, TurnTrace.Node parent) {
        var restore = parent.child("MEMORY_RESTORE","恢复近期对话").attr("dirty", rebuild);
        try {
            agentRuntime.restoreState(userId, sessionId, rebuild,
                    () -> loadRecentAgentContext(sessionId, summary.throughTurnId()), lock, restore);
            restore.end("SUCCESS");
            agentRuntime.compactHistory(userId, sessionId, lock, parent);
        } catch (RuntimeException e) {
            restore.error(e);
            throw e;
        }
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

    /** 异常收尾不能覆盖原始错误，数据库暂不可用时由孤儿扫描兜底。 */
    private void abort(String userId, TurnExecution execution, boolean interrupted, String reason,
                       AttemptDiagnostic diagnostic, String code) {
        try {
            if (turnTransactionService.abort(userId, execution, interrupted, reason)) {
                diagnostic.confirmed(interrupted ? "INTERRUPTED" : "FAILED", code);
            }
        } catch (RuntimeException error) {
            LOGGER.warn("结束执行失败，execution={}", execution, error);
        }
    }

    /** 先释放会话锁，随后异步保存本次执行的诊断。 */
    private void release(SessionLock lock, AttemptDiagnostic diagnostic) {
        var release = diagnostic.root().child("SESSION_UNLOCK","释放会话锁");
        try {
            lock.release();
            release.end("SUCCESS");
        } catch (RuntimeException error) {
            release.error(error);
            throw error;
        } finally {
            diagnostic.released();
        }
    }

    /** 清除 AgentState，Redis 暂时不可用时保留原业务异常。 */
    private void clearAgentState(String userId, String sessionId) {
        try {
            agentRuntime.clearState(userId, sessionId);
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
