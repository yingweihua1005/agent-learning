package com.ai.agentlearning.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.agentlearning.observability.DiagnosticSettings;
import com.ai.agentlearning.observability.DiagnosticWriter;
import static org.mockito.ArgumentMatchers.argThat;
import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.agent.ConversationSummary;
import com.ai.agentlearning.agent.RollingSummary;
import com.ai.agentlearning.concurrency.RedisLockService;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.config.ConcurrencyProperties;
import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.exception.TokenBudgetExceededException;
import com.ai.agentlearning.knowledge.KnowledgeFallback;
import com.ai.agentlearning.knowledge.KnowledgeResult;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.TurnTransactionService;
import com.ai.agentlearning.entity.TurnExecution;
import io.agentscope.core.event.AgentEvent;
import java.lang.reflect.Field;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * 短期记忆「待提交标记」清除时机的回归测试。
 *
 * <p><b>锁定的语义</b>：标记只在 {@code commitAnswer} 确认「MySQL 提交 + 缓存裁剪」都成功时清除；
 * <b>任何失败或取消路径都不得清除</b>。
 *
 * <p><b>为什么失败路径不能清</b>（本测试存在的原因）：AgentScope 的
 * {@code saveStateAfterCallFailure} 在调用失败时仍会执行 {@code saveStateToSession}，
 * 把已追加本轮提问的半轮状态写进 Redis。E2E 实测：token 准入 fail-closed 拒绝（模型从未被调用）
 * 之后，状态版本号仍然递增、{@code context} 末尾留下没有对应回答的 USER 消息。
 * 因此「模型是否被调用」「是否观察到事件」都不能作为「Redis 是否被写脏」的判据——
 * 早期版本据此在 {@code doFinally} 里清标记，会让下一轮沿用这份半轮脏状态，属于必须防止的回退。
 *
 * <p>依赖全部用 Mockito 隔离：{@link SessionLock} 是 final 类，Mockito 5 默认使用 inline
 * mock maker，可以直接 mock。真实 Redis/MySQL 不参与。
 */
class ConversationServiceImplStateWriteTest {

    /** 被测业务实现，依赖用反射注入 mock。 */
    private ConversationServiceImpl service;

    /** mock 的会话锁：用于断言标记清除与释放的调用。 */
    private SessionLock lock;

    /** mock 的运行时：控制模型事件流。 */
    private AgentRuntime runtime;

    /** mock 的轮次仓储：失败/中断收口不应真正落库。 */
    private TurnRepository turnRepository;
    private TurnTransactionService transactionService;
    private final DiagnosticWriter writer = mock(DiagnosticWriter.class);

    /** 测试用会话标识（必须是合法 UUID，否则会被 normalizeSessionId 拒绝）。 */
    private static final String SESSION = "1e89eb8f-81f3-41ac-b2fa-57dadd7131f8";

    /** 测试用请求键。 */
    private static final String REQUEST_ID = "req-1";

    /** 每个测试前构造被测对象并注入 mock 依赖。 */
    @BeforeEach
    void setUp() throws Exception {
        service = new ConversationServiceImpl();
        lock = mock(SessionLock.class);
        runtime = mock(AgentRuntime.class);
        turnRepository = mock(TurnRepository.class);

        RedisLockService lockService = mock(RedisLockService.class);
        when(lockService.tryAcquire(anyString(), anyString())).thenReturn(lock);

        transactionService = mock(TurnTransactionService.class);
        when(transactionService.begin(anyString(), eq(SESSION), eq(false), any(), eq(lock)))
                .thenReturn(new TurnTransactionService.Admission(new TurnExecution(SESSION, "t", 2), null));

        ConversationSessionRepository sessionRepository = mock(ConversationSessionRepository.class);
        when(sessionRepository.existsByUser(anyString(), anyString())).thenReturn(true);

        when(sessionRepository.loadSummary(anyString(), anyString())).thenReturn(ConversationSummary.EMPTY);
        RollingSummary rollingSummary = mock(RollingSummary.class);
        when(rollingSummary.refresh(anyString(), any(), any(), any()))
                .thenReturn(Mono.just(ConversationSummary.EMPTY));
        setField("rollingSummary", rollingSummary);
        setField("diagnosticSettings", new DiagnosticSettings(true,true,300,14));
        setField("diagnosticWriter", writer);
        setField("agentRuntime", runtime);
        setField("sessionRepository", sessionRepository);
        setField("turnRepository", turnRepository);
        setField("memoryProperties", new MemoryProperties("redis://localhost:6379", Duration.ofHours(48), 20));
        setField("concurrencyProperties", new ConcurrencyProperties(
                Duration.ofSeconds(15), Duration.ofMinutes(5), Duration.ofMinutes(2),
                Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofMinutes(1)));
        setField("lockService", lockService);
        setField("turnTransactionService", transactionService);

        // 锁的默认行为：上轮干净（不触发 rebuild）、永不主动失锁。
        when(lock.beginStateWrite(anyString(), any())).thenReturn(false);
        when(lock.onLost()).thenReturn(Mono.never());
        when(lock.isOwner()).thenReturn(true);
    }

    /** 用反射把 mock 注入 ConversationServiceImpl 的私有 @Resource 字段。 */
    private void setField(String name, Object value) throws Exception {
        Field field = ConversationServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(service, value);
    }

    /** 构造一条本次测试使用的提问请求。 */
    private QuestionRequest request() {
        return new QuestionRequest(SESSION, "什么是分布式锁", REQUEST_ID);
    }

    @Test void startLinksToThisAttemptEvenWhenThereIsNoDelta() {
        when(runtime.streamEvents(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Flux.just(new KnowledgeFallback(KnowledgeResult.EMPTY)));
        var start = service.askStream("agent-learning-user", request()).collectList().block().getFirst();
        org.junit.jupiter.api.Assertions.assertEquals("t", start.data().get("turnId"));
        org.junit.jupiter.api.Assertions.assertEquals(2, start.data().get("attemptNo"));
        org.junit.jupiter.api.Assertions.assertEquals(false, start.data().get("replayed"));
    }

    @Test void policyFallbackCommitsExactlyOnceAndLeavesRedisForRebuild() {
        var fallback = new KnowledgeFallback(KnowledgeResult.EMPTY);
        when(runtime.streamEvents(anyString(), anyString(), anyString(), any(), any())).thenReturn(Flux.just(fallback));
        StepVerifier.create(service.askStream("agent-learning-user", request()))
                .expectNextMatches(c -> c.event().equals("start"))
                .expectNextMatches(c -> c.event().equals("done")
                        && fallback.getResult().getTextContent().equals(c.data().get("answer")))
                .verifyComplete();
        verify(transactionService).completeTurn(eq("agent-learning-user"), eq(new TurnExecution(SESSION, "t", 2)),
                eq(fallback.getResult().getTextContent()), eq(lock), any());
        verify(lock, timeout(2000)).release();
        verify(lock, never()).finishStateWrite(anyString());
    }

    /**
     * token 准入 fail-closed 拒绝：模型从未被调用、零事件，但<b>仍然不能清标记</b>。
     *
     * <p>AgentScope 的失败路径会保存状态，标记必须留给下一轮从 MySQL 重建。
     * 这条断言是防止「按是否观察到事件清标记」这一错误判据回退的直接防线。
     *
     * <p><b>为什么用 timeout 断言</b>：{@code doFinally} 在终止信号送达下游<b>之后</b>、
     * 且在 {@code publishOn} 的事件线程上执行，{@code blockLast()} 返回时它可能还没跑完；
     * 直接 verify 会偶发失败，改为等待式断言才能稳定地判定行为。
     */
    @Test
    @DisplayName("token 准入拒绝时保留待提交标记")
    void keepsDirtyMarkWhenTokenRejected() {
        when(runtime.streamEvents(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Flux.error(new TokenBudgetExceededException(68, 40)));

        service.askStream("agent-learning-user", request()).blockLast();

        // 先等终止信号处理完（以释放锁为标志），再断言「从未清过标记」。
        verify(lock, timeout(2000)).release();
        verify(lock, after(300).never()).finishStateWrite(anyString());
        // 失败轮次必须收口，不能停在 RUNNING。
        verify(transactionService, timeout(2000)).abort(anyString(), eq(new TurnExecution(SESSION, "t", 2)), eq(false), anyString());
    }

    /**
     * 已产生事件后出错：AgentScope 可能已写半轮状态，必须保留标记让下一轮重建。
     */
    @Test
    @DisplayName("已产生事件后出错时保留待提交标记")
    void keepsDirtyMarkWhenEventsObservedThenError() {
        AgentEvent event = mock(AgentEvent.class);
        when(runtime.streamEvents(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Flux.concat(Flux.just(event), Flux.error(new IllegalStateException("模型中断"))));

        service.askStream("agent-learning-user", request()).blockLast();

        verify(lock, timeout(2000)).release();
        verify(lock, after(300).never()).finishStateWrite(anyString());
        verify(transactionService, timeout(2000)).abort(anyString(), eq(new TurnExecution(SESSION, "t", 2)), eq(false), anyString());
    }

    /**
     * 客户端断开：{@code onCallCancelled} 可能已保存状态，不清标记。
     *
     * <p>必须先消费掉 {@code start} 事件再取消：{@code askStream} 返回的是
     * {@code Flux.concat(start, buildChunks(...))}，若在内部流被订阅之前就取消，
     * {@code doFinally} 根本不会注册，断言会假失败。
     */
    @Test
    @DisplayName("客户端断开时保留待提交标记")
    void keepsDirtyMarkOnCancel() {
        when(transactionService.abort(anyString(),any(),eq(true),anyString())).thenReturn(true);
        when(runtime.streamEvents(anyString(), anyString(), anyString(), any(), any())).thenReturn(Flux.never());

        StepVerifier.create(service.askStream("agent-learning-user", request()))
                .expectNextMatches(chunk -> "start".equals(chunk.event()))
                .thenAwait(Duration.ofMillis(200))
                .thenCancel()
                .verify();

        verify(lock, timeout(2000)).release();
        verify(lock, after(300).never()).finishStateWrite(anyString());
        verify(transactionService, timeout(2000)).abort(anyString(), eq(new TurnExecution(SESSION, "t", 2)), eq(true), anyString());
        verify(writer, timeout(2000)).submit(argThat(snapshot -> snapshot.status().equals("INTERRUPTED")
                && snapshot.errorCode().equals("CLIENT_DISCONNECTED") && snapshot.count("SESSION_UNLOCK")==1));
    }

    /**
     * 无论走哪条终止路径，会话锁都必须释放。
     *
     * <p>锁泄漏会让会话被占死到租约到期，是比标记残留严重得多的问题；
     * 单独用一条用例守住「doFinally 一定释放锁」这个不变量。
     */
    @Test
    @DisplayName("失败路径仍释放会话锁")
    void releasesLockOnFailure() {
        when(runtime.streamEvents(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Flux.error(new IllegalStateException("模型不可用")));

        service.askStream("agent-learning-user", request()).blockLast();

        verify(lock, timeout(2000)).release();
        // abort 未赢得数据库条件更新，不能覆盖另一线程的成功结果。
        verify(writer, after(100).never()).submit(any());
    }
}
