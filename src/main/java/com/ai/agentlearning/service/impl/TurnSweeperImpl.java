package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.observability.DiagnosticSettings;
import com.ai.agentlearning.observability.DiagnosticWriter;
import com.ai.agentlearning.observability.TurnTrace;
import com.ai.agentlearning.concurrency.RedisLockService;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.config.ConcurrencyProperties;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.TurnSweeper;
import com.ai.agentlearning.service.TurnTransactionService;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.entity.TurnExecution;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * {@link TurnSweeper} 的实现，回收超时仍停在 RUNNING 的孤儿轮次。
 *
 * <p><b>多实例要求</b>：本任务在每个 Pod 上都会被调度，因此<b>必须</b>先抢一把分布式锁，
 * 保证同一时刻只有一个实例执行扫描。否则多个 Pod 会同时扫到同一批行并各自更新——
 * 不会写坏数据（更新带 {@code status = RUNNING} 条件），但会产生重复的数据库写与指标噪声。
 *
 * <p><b>阈值关系</b>：{@code orphan-turn-timeout} 必须大于 {@code session-lock-max-hold}，
 * 由 {@link ConcurrencyProperties} 的启动校验强制为至少 1.5 倍。否则会把仍在正常运行的
 * 轮次误判成孤儿。
 *
 * <p>调度由 {@code SchedulingConfiguration} 显式注册，不使用 {@code @Scheduled} 注解：
 * {@code fixedDelayString} 只接受毫秒数或 ISO-8601 时长字符串，写 {@code 1m} 会在启动时抛
 * {@code NumberFormatException}；显式注册可以直接把 {@link Duration} 交给调度器，语义无歧义。
 */
@Service
public class TurnSweeperImpl implements TurnSweeper {

    private static final Logger LOGGER = LoggerFactory.getLogger(TurnSweeperImpl.class);

    /** 扫描任务自身的分布式锁键名；与业务会话锁分开命名，避免互相干扰。 */
    private static final String SWEEP_LOCK_KEY = "agent-learning:lock:turn-sweep";
    /**
     * 扫描任务锁的租约时长。
     *
     * <p>刻意远大于扫描动作本身的耗时：扫描只是一次带条件的批量 UPDATE，正常在秒级完成。
     * 设 60s 是为了「即便某个 Pod 抢到锁后立刻崩溃，一分钟内其他 Pod 就能接手」，
     * 而不是为了让锁覆盖多长的业务窗口。租约与最长持有时长相同，因此不会安排看门狗续期。
     */
    private static final Duration SWEEP_LOCK_TTL = Duration.ofSeconds(60);
    /** 写入 error_reason 的原因文案；面向用户，需脱敏。 */
    private static final String ORPHAN_REASON = "处理超时，已自动关闭";

    /** turn 表数据访问层。 */
    @Resource
    private TurnRepository turnRepository;
    @Resource private DiagnosticSettings diagnosticSettings;
    @Resource private DiagnosticWriter diagnosticWriter;
    @Resource
    private TurnTransactionService transactions;
    /** 分布式锁服务，用于保证多 Pod 下只有一个实例执行扫描。 */
    @Resource
    private RedisLockService lockService;
    /** 并发配置：孤儿判定阈值与扫描间隔。 */
    @Resource
    private ConcurrencyProperties properties;
    /** 指标注册表；Counter 注册需要它。 */
    @Resource
    private MeterRegistry meterRegistry;
    /** 被回收的孤儿轮次计数。 */
    private Counter expiredCounter;
    /** 扫描任务未抢到锁（正常，说明别的 Pod 在执行）计数。 */
    private Counter skippedCounter;

    /** 依赖注入完成后注册两个 Counter；它们依赖 {@code meterRegistry} 已就位。 */
    @PostConstruct
    public void initMetrics() {
        this.expiredCounter = Counter.builder("agent.turn.orphan")
                .tag("result", "expired").register(meterRegistry);
        this.skippedCounter = Counter.builder("agent.turn.orphan")
                .tag("result", "skipped").register(meterRegistry);
    }

    /**
     * 扫描并回收孤儿轮次。
     *
     * <p>本方法吞掉所有异常：定时任务抛异常只会被调度器记一条日志，
     * 显式捕获是为了保证锁在 {@code finally} 中释放，不会因为一次数据库抖动让锁挂到租约到期。
     *
     * <p>抢不到锁说明另一个 Pod 正在扫描，本次直接跳过——这是多实例下的正常现象，
     * 不是故障，因此只计数、不打日志，避免噪音。
     */
    @Override
    public void sweep() {
        SessionLock lock = null;
        try {
            lock = lockService.tryAcquire(SWEEP_LOCK_KEY, "turn-sweep", SWEEP_LOCK_TTL, SWEEP_LOCK_TTL);
            if (lock == null) {
                skippedCounter.increment();
                return;
            }
            LocalDateTime startedBefore = LocalDateTime.now().minus(properties.orphanTurnTimeout());
            int expired = 0;
            for (Turn row : turnRepository.expiredAttempts(startedBefore)) {
                if (transactions.abort(row.getUserId(), TurnExecution.of(row), true, ORPHAN_REASON)) {
                    expired++;
                    if (diagnosticSettings.allows(row.getUserId())) {
                        diagnosticWriter.submit(TurnTrace.recovered(row.getUserId(), TurnExecution.of(row),
                                row.getAttemptStartedAt().atZone(java.time.ZoneId.systemDefault()).toInstant()));
                    }
                }
            }
            if (expired > 0) {
                expiredCounter.increment(expired);
                LOGGER.info("回收孤儿轮次 {} 条，判定阈值 attemptStartedAt < {}", expired, startedBefore);
            }
        } catch (RuntimeException exception) {
            // 扫描失败不影响业务链路：孤儿只是历史展示问题，不是数据损坏。
            LOGGER.warn("回收孤儿轮次失败", exception);
        } finally {
            if (lock != null) {
                lock.release();
            }
        }
    }
}
