package com.ai.agentlearning.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 会话并发保护相关的配置：分布式锁租约、最长持有时长与孤儿轮次回收阈值。 */
@ConfigurationProperties("agent.concurrency")
public record ConcurrencyProperties(
        /** 单次会话锁的租约时长；到期后锁自动释放，防止进程崩溃后永久占死会话。 */
        Duration sessionLockTtl,
        /** 单次会话锁的最长持有时长；看门狗续期累计超过该值后不再续期，避免死锁式续期。 */
        Duration sessionLockMaxHold,
        /** 模型本轮生成的总时限；持续收到分片也不会重新计时。 */
        Duration generationTimeout,
        /** SSE 空闲期间发送注释帧的间隔，用于维持连接并发现客户端已断开。 */
        Duration heartbeatInterval,
        /** 轮次处于 RUNNING 超过该时长即视为孤儿，由回收任务置为 INTERRUPTED。 */
        Duration orphanTurnTimeout,
        /** 孤儿回收任务的执行间隔。 */
        Duration orphanSweepInterval) {

    /** 启动时校验并发配置，避免无效参数让保护机制失效或互相打架。 */
    public ConcurrencyProperties {
        if (sessionLockTtl == null || sessionLockTtl.isZero() || sessionLockTtl.isNegative()) {
            throw new IllegalArgumentException("agent.concurrency.session-lock-ttl must be positive");
        }
        if (sessionLockMaxHold == null || sessionLockMaxHold.isZero() || sessionLockMaxHold.isNegative()) {
            throw new IllegalArgumentException("agent.concurrency.session-lock-max-hold must be positive");
        }
        // 为落库、裁剪和释放锁留出余量，不能把模型调用时限设到租约上限之后。
        if (generationTimeout == null || generationTimeout.isZero() || generationTimeout.isNegative()
                || generationTimeout.compareTo(sessionLockMaxHold) >= 0) {
            throw new IllegalArgumentException(
                    "agent.concurrency.generation-timeout must be positive and shorter than session-lock-max-hold");
        }
        if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new IllegalArgumentException("agent.concurrency.heartbeat-interval must be positive");
        }
        if (orphanTurnTimeout == null || orphanTurnTimeout.isZero() || orphanTurnTimeout.isNegative()) {
            throw new IllegalArgumentException("agent.concurrency.orphan-turn-timeout must be positive");
        }
        if (orphanSweepInterval == null || orphanSweepInterval.isZero() || orphanSweepInterval.isNegative()) {
            throw new IllegalArgumentException("agent.concurrency.orphan-sweep-interval must be positive");
        }
        // 回收阈值必须大于锁的最长持有时长，否则会把正常进行中的轮次误判成孤儿并改写状态。
        // 留 1.5 倍余量：让回收任务在「锁已经放弃续期」之后才动手，而不是两者同时发生。
        if (orphanTurnTimeout.compareTo(sessionLockMaxHold.multipliedBy(3).dividedBy(2)) < 0) {
            throw new IllegalArgumentException(
                    "agent.concurrency.orphan-turn-timeout must be at least 1.5x session-lock-max-hold");
        }
    }
}
