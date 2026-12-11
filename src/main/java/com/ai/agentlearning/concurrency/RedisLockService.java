package com.ai.agentlearning.concurrency;

import com.ai.agentlearning.config.ConcurrencyProperties;
import com.ai.agentlearning.exception.LockUnavailableException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.SetParams;

/**
 * 基于 Redis 的分布式锁服务，用于让同一会话的并发请求在正常路径上就不冲突。
 *
 * <p>与 AgentScope 自带的乐观锁是<b>分层关系，不是二选一</b>：
 * <ul>
 *   <li>本服务是<b>事前防御</b>——冲突在正常路径上不发生。跨 Pod 有效，这是它相对框架
 *       进程内 {@code callGates} 的核心价值。</li>
 *   <li>乐观锁（{@code ConflictPolicy.FAIL}）是<b>最后兜底</b>——只在锁租约过期或 Redis 抖动
 *       导致两个请求短暂重叠时才触发。</li>
 * </ul>
 *
 * <p>实现要点：
 * <ol>
 *   <li>加锁用 {@code SET key token NX PX ttl}，单条命令在 Redis 里是原子的；token 是随机
 *       UUID，用来标识「谁持锁」。</li>
 *   <li>释放用 Lua 脚本先比对 token 再删除。<b>不能直接 DEL</b>：如果 A 的锁因租约到期被 B 抢到，
 *       A 的 finally 会误删 B 的锁，于是两个请求同时持锁——这是分布式锁最经典的坑。</li>
 *   <li>租约到期前由看门狗续期（间隔为租约的 1/3）。租约是防止进程崩溃后永久占死会话的兜底，
 *       不能因此假设「一次问答一定能在租约内跑完」——流式调用挂 60s 以上是常态。</li>
 *   <li>续期有最长持有时长上限，到点后停止续期，让锁自然过期。避免业务卡死时无限续期，
 *       把一个会话永久锁死。</li>
 *   <li>Redis 不可用时抛 {@link LockUnavailableException}，<b>绝不降级为无锁</b>。</li>
 * </ol>
 */
@Component
public class RedisLockService {

    private static final Logger LOGGER = LoggerFactory.getLogger(RedisLockService.class);

    /**
     * 释放脚本：仅当键的值等于传入 token 时才删除。
     *
     * <p>整个「读值 → 比对 → 删除」在 Redis 单线程里原子执行，因此不存在「比对通过之后、
     * 删除之前键被换成别人的 token」的窗口。
     */
    private static final String RELEASE_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """;

    /** 续期周期相对租约时长的比例：取 1/3，保证两次续期之间至少还有一次容错机会。 */
    private static final int RENEW_INTERVAL_DIVISOR = 3;
    /** 续期最小间隔；避免配置了极短租约时把 Redis 打爆。 */
    private static final long MIN_RENEW_INTERVAL_MILLIS = 1000L;

    /** 状态存储与锁共用的 Redis 客户端。 */
    @Resource
    private JedisPooled jedis;
    /** 并发配置：租约时长与最长持有时长。 */
    @Resource
    private ConcurrencyProperties properties;
    /** 指标注册表；Counter 注册需要它。 */
    @Resource
    private MeterRegistry meterRegistry;
    /** 看门狗续期用的调度器；线程设为守护线程，不阻止 JVM 退出。 */
    private ScheduledExecutorService renewalExecutor;
    /** 加锁成功计数。 */
    private Counter acquiredCounter;
    /** 加锁因被他人占用而失败计数。 */
    private Counter busyCounter;
    /** 加锁因 Redis 故障而失败计数。 */
    private Counter errorCounter;
    /** 续期失败（锁已丢失或已达最长持有时长）计数。 */
    private Counter renewalLostCounter;

    /**
     * 依赖注入完成后创建续期调度器并注册四个 Counter。
     *
     * <p>这两件事都依赖注入进来的 {@code meterRegistry}，因此放在 {@code @PostConstruct}
     * 而不是字段声明处——字段注入的赋值发生在本方法之前，这里可以安全使用。
     */
    @PostConstruct
    public void init() {
        this.renewalExecutor = Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "session-lock-renewal");
            // 守护线程：应用退出时不必等续期任务结束，避免关闭流程被卡住。
            thread.setDaemon(true);
            return thread;
        });
        this.acquiredCounter = Counter.builder("agent.session.lock")
                .tag("result", "acquired").register(meterRegistry);
        this.busyCounter = Counter.builder("agent.session.lock")
                .tag("result", "busy").register(meterRegistry);
        this.errorCounter = Counter.builder("agent.session.lock")
                .tag("result", "error").register(meterRegistry);
        this.renewalLostCounter = Counter.builder("agent.session.lock.renewal")
                .tag("result", "lost").register(meterRegistry);
    }

    /**
     * 尝试获取一把带看门狗续期的锁；拿不到立即返回 null，不排队、不自旋。
     *
     * <p><b>为什么拿不到就拒绝而不是排队等待</b>：
     * <ol>
     *   <li>前端已有禁用按钮 + 排队语义，服务端再排队只会让请求堆积；</li>
     *   <li>明确拒绝能让调用方（尤其是渠道回调、脚本）立刻知道「上一条还没完」；</li>
     *   <li>排队会占住 Tomcat 线程，SSE 场景下一次请求可能挂 60s。</li>
     * </ol>
     *
     * @param key         锁的 Redis 键名
     * @param description 用于日志与指标的可读描述，通常是 sessionId
     * @return 持有凭证；锁被他人占用时返回 null
     * @throws LockUnavailableException Redis 不可用，无法判断锁状态
     */
    public SessionLock tryAcquire(String key, String description) {
        return tryAcquire(key, description, properties.sessionLockTtl(), properties.sessionLockMaxHold());
    }

    /**
     * 以指定的租约与最长持有时长获取锁；{@code maxHold} 不大于 {@code ttl} 时不安排续期。
     *
     * @param key         锁的 Redis 键名
     * @param description 用于日志与指标的可读描述
     * @param ttl         租约时长
     * @param maxHold     最长持有时长
     * @return 持有凭证；锁被他人占用时返回 null
     * @throws LockUnavailableException Redis 不可用
     */
    public SessionLock tryAcquire(String key, String description, Duration ttl, Duration maxHold) {
        String token = UUID.randomUUID().toString();
        String result;
        try {
            // NX + PX 是一条命令：Redis 单线程保证「不存在才写入」和「写入即带过期时间」同时生效，
            // 不会出现加锁成功但过期时间丢失的中间态。
            result = jedis.set(key, token, SetParams.setParams().nx().px(ttl.toMillis()));
        } catch (JedisException exception) {
            errorCounter.increment();
            // fail-closed：Redis 挂了就不能判断会话是否被占用，此时放行等于把并发保护悄悄关掉。
            throw new LockUnavailableException("分布式锁不可用，无法安全处理会话请求", exception);
        }
        if (result == null) {
            busyCounter.increment();
            LOGGER.info("会话锁被占用，拒绝本次请求，key={}, description={}", key, description);
            return null;
        }
        acquiredCounter.increment();
        LockRenewal renewal = startRenewal(key, token, description, ttl, maxHold);
        return new SessionLock(this, key, token, description, renewal);
    }

    /**
     * 启动看门狗续期任务。
     *
     * @param key         锁键名
     * @param token       持有令牌
     * @param description 可读描述
     * @param ttl         租约时长
     * @param maxHold     最长持有时长
     * @return 续期任务；无需续期时返回 null
     */
    private LockRenewal startRenewal(String key, String token, String description,
            Duration ttl, Duration maxHold) {
        // 租约不短于最长持有时长时无需续期：续期只会让锁活得更久，没有意义。
        if (maxHold.compareTo(ttl) <= 0) {
            return null;
        }
        LockRenewal renewal = new LockRenewal(jedis, key, token, description, ttl, maxHold,
                renewalLostCounter::increment);
        long intervalMillis = Math.max(MIN_RENEW_INTERVAL_MILLIS, ttl.toMillis() / RENEW_INTERVAL_DIVISOR);
        ScheduledFuture<?> future = renewalExecutor.scheduleAtFixedRate(
                renewal, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        renewal.attachFuture(future);
        return renewal;
    }

    /**
     * 用 Lua 校验 token 后释放锁。
     *
     * <p>由 {@link SessionLock#release()} 调用。释放失败只记录日志，不向上抛：
     * 调用点通常在 {@code finally} / {@code doFinally} 里，抛异常会盖掉真正的业务异常。
     *
     * @param key         锁键名
     * @param token       持有令牌
     * @param description 可读描述
     */
    void releaseKey(String key, String token, String description) {
        try {
            Object result = jedis.eval(RELEASE_SCRIPT, List.of(key), List.of(token));
            if (result instanceof Number number && number.longValue() == 0L) {
                // 锁已不属于本次持有者：可能是租约到期后被他人抢到，也可能是被重复释放。
                // 这不是错误，但需要留痕，因为它意味着两个请求曾经重叠，乐观锁可能已被触发。
                LOGGER.warn("释放会话锁时发现锁已不属于本次持有者，key={}, description={}", key, description);
            }
        } catch (JedisException exception) {
            // 释放失败只能等租约自然过期；不能因此让业务请求失败。
            LOGGER.warn("释放会话锁失败，将等待租约过期，key={}, description={}", key, description, exception);
        }
    }

    /** 应用关闭前停止续期调度器，避免残留线程。 */
    @PreDestroy
    public void shutdown() {
        renewalExecutor.shutdownNow();
    }
}
