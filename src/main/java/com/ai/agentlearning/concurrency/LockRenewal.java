package com.ai.agentlearning.concurrency;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPooled;

/**
 * 一把锁对应的看门狗续期任务。
 *
 * <p>把续期逻辑做成自包含的任务对象，而不是散落在锁服务里的匿名任务，原因有两个：
 * <ol>
 *   <li>任务必须能<b>自己停掉自己</b>。锁丢失（租约过期后被他人抢到）或达到最长持有时长时，
 *       后续调度必须立即停止，否则会一直对着一把不属于自己的锁空转续期。</li>
 *   <li>任务与持有凭证 {@link SessionLock} 需要共享「已停止」状态。释放锁时先停续期再删键，
 *       这个顺序不能反——如果先删键再停续期，续期任务可能刚好在中间把过期时间写回去，
 *       让一把本该消失的锁复活。</li>
 * </ol>
 *
 * <p>本类的 {@link #run()} 在调度线程上执行，<b>任何异常都必须吞掉</b>：
 * {@code scheduleAtFixedRate} 一旦任务抛异常就会静默停止后续调度，
 * 那样锁会在无人续期的情况下过期，比抛出异常更难排查。
 */
final class LockRenewal implements Runnable {

    private static final Logger LOGGER = LoggerFactory.getLogger(LockRenewal.class);

    /**
     * 续期脚本：仅当键的值仍等于本 token 时才延长过期时间。
     *
     * <p>返回 1 表示续期成功；返回 0 表示锁已不属于本持有者（租约过期后被他人抢到，或已被主动释放）。
     */
    private static final String RENEW_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """;

    /** 状态存储与锁共用的 Redis 客户端。 */
    private final JedisPooled jedis;
    /** 锁键名。 */
    private final String key;
    /** 持有令牌；续期脚本用它确认锁仍属于本次持有者。 */
    private final String token;
    /** 用于日志的可读描述，通常是 sessionId。 */
    private final String description;
    /** 每次续期写入的租约时长。 */
    private final long ttlMillis;
    /** 续期的截止时刻（{@code System.nanoTime()} 基准）；超过后不再续期。 */
    private final long deadlineNanos;
    /** 续期失败（锁丢失或已达最长持有时长）时回调，用于计数。 */
    private final Runnable onLost;
    /** 续期是否已停止。 */
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    /** 调度器返回的任务句柄；由 {@link #attachFuture} 在调度成功后回填。 */
    private volatile ScheduledFuture<?> future;

    /**
     * 创建续期任务。
     *
     * @param jedis         Redis 客户端
     * @param key           锁键名
     * @param token         持有令牌
     * @param description   可读描述
     * @param ttl           每次续期写入的租约时长
     * @param maxHold       最长持有时长
     * @param onLost        续期失败时的回调，用于指标计数
     */
    LockRenewal(JedisPooled jedis, String key, String token, String description,
            Duration ttl, Duration maxHold, Runnable onLost) {
        this.jedis = jedis;
        this.key = key;
        this.token = token;
        this.description = description;
        this.ttlMillis = ttl.toMillis();
        this.deadlineNanos = System.nanoTime() + maxHold.toNanos();
        this.onLost = onLost;
    }

    /**
     * 回填调度句柄，使 {@link #stop()} 能够取消后续调度。
     *
     * @param future 调度器返回的任务句柄
     */
    void attachFuture(ScheduledFuture<?> future) {
        this.future = future;
        // 极小概率下任务在 attach 之前就已判定需要停止（例如加锁后立刻被释放），
        // 此时补一次取消，避免留下一个永远不会被清理的周期任务。
        if (stopped.get()) {
            future.cancel(false);
        }
    }

    /**
     * 停止续期。
     *
     * <p>幂等。取消调度时不中断正在执行的那一次续期：中断会让 Lua 脚本执行到一半，
     * 语义难以推理；让它跑完即可，token 校验保证它不会误伤别人的锁。
     *
     * @return 若本次调用真正停止了续期则返回 true，已停止过则返回 false
     */
    boolean stop() {
        if (!stopped.compareAndSet(false, true)) {
            return false;
        }
        ScheduledFuture<?> scheduled = future;
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        return true;
    }

    /** 返回续期是否已停止。 */
    boolean isStopped() {
        return stopped.get();
    }

    /**
     * 执行一次续期；锁已丢失或已达最长持有时长时停止后续调度。
     *
     * <p>三种停止情形：
     * <ol>
     *   <li>已显式停止（锁被释放）——直接返回，不触碰 Redis。</li>
     *   <li>达到最长持有时长——停止续期，让锁自然过期。<b>不主动删除</b>：此刻业务可能仍在运行，
     *       主动放锁会让另一个请求进来重叠执行；交由乐观锁兜底更安全。</li>
     *   <li>Redis 中的 token 已不是本 token——锁已丢失，停止续期并告警。</li>
     * </ol>
     */
    @Override
    public void run() {
        if (stopped.get()) {
            return;
        }
        try {
            if (System.nanoTime() >= deadlineNanos) {
                onLost.run();
                LOGGER.warn("会话锁已达最长持有时长，停止续期并等待租约自然过期，key={}, description={}",
                        key, description);
                stop();
                return;
            }
            Object result = jedis.eval(RENEW_SCRIPT, List.of(key),
                    List.of(token, Long.toString(ttlMillis)));
            if (!(result instanceof Number number) || number.longValue() != 1L) {
                onLost.run();
                LOGGER.warn("会话锁续期失败，锁可能已过期或被其他实例持有，key={}, description={}",
                        key, description);
                stop();
            }
        } catch (RuntimeException exception) {
            // 吞掉异常：任务抛异常会让 scheduleAtFixedRate 静默停止后续调度，
            // 那样锁会在无人续期的情况下过期，比记录一条日志更难排查。
            onLost.run();
            LOGGER.warn("会话锁续期异常，key={}, description={}", key, description, exception);
            stop();
        }
    }
}
