package com.ai.agentlearning.concurrency;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 一次分布式锁的持有凭证。
 *
 * <p>与 Redisson 的 {@code RLock} 的关键区别：<b>不绑定线程</b>。流式问答里加锁发生在 Tomcat
 * 请求线程（同步前置阶段），解锁却发生在 Reactor 的事件线程（{@code doFinally}），两者不是
 * 同一个线程。基于线程绑定的锁实现会在解锁时报「当前线程不持有该锁」，因此这里用
 * 「键 + 随机 token」表达持有关系，释放时由 Lua 脚本校验 token。
 *
 * <p>释放是幂等的：重复调用 {@link #release()} 只有第一次真正执行，避免
 * {@code doFinally} 与异常收尾路径重复删除。
 */
public final class SessionLock {

    /** 提供底层 Redis 操作与指标计数的锁服务。 */
    private final RedisLockService service;
    /** 锁在 Redis 中的键名。 */
    private final String key;
    /** 本次持有的随机令牌；释放时必须与 Redis 中的值一致才会被删除。 */
    private final String token;
    /** 用于日志与指标的可读描述（通常是 sessionId 或任务名）。 */
    private final String description;
    /** 看门狗续期任务；无续期时为 null。 */
    private final LockRenewal renewal;
    /** 看门狗无法继续保证租约时由它发出；正常主动释放不触发此信号。 */
    private final Sinks.Empty<Void> lost;
    /** 释放是否已执行，保证幂等。 */
    private final AtomicBoolean released = new AtomicBoolean(false);

    /**
     * 创建持有凭证；仅供 {@link RedisLockService} 在成功加锁后构造。
     *
     * @param service     锁服务
     * @param key         Redis 键名
     * @param token       随机令牌
     * @param description 可读描述
     * @param renewal     看门狗续期任务，可为 null
     * @param lost        租约失效信号
     */
    SessionLock(RedisLockService service, String key, String token, String description,
            LockRenewal renewal, Sinks.Empty<Void> lost) {
        this.service = service;
        this.key = key;
        this.token = token;
        this.description = description;
        this.renewal = renewal;
        this.lost = lost;
    }

    /**
     * 等待失去租约；流可以据此取消模型订阅，而不是继续使用已不属于本轮的状态。
     *
     * <p>看门狗续期失败（锁被他人抢到，或已达最长持有时长）时发出信号。
     * 正常主动 {@link #release()} 不会触发它——主动释放说明本轮已经收尾，
     * 不需要再通知正在进行的流。
     *
     * @return 失去租约时完成，否则一直挂起
     */
    public Mono<Void> onLost() {
        return lost.asMono();
    }

    /**
     * 提交结果前确认真实租约仍有效；数据库也会独立检查当前执行者。
     *
     * <p>直接读 Redis 而不依赖看门狗的通知时序：通知是异步的，可能在租约已经过期之后
     * 才送达；提交前再查一次可以在最关键的位置拦住「用别人的锁提交」。
     *
     * @return 本轮仍是 Redis 中记录的持有者时返回 true
     */
    public boolean isOwner() {
        return !released.get() && service.isOwner(this);
    }

    /**
     * 在持有租约时标记状态为待提交；返回是否需要丢弃前一轮的缓存快照。
     *
     * @param dirtyKey 待提交标记的 Redis 键名
     * @param ttl      标记的存活时长
     * @return 上一轮留下未提交标记时返回 true，此时必须从 MySQL 重建
     */
    public boolean beginStateWrite(String dirtyKey, Duration ttl) {
        return service.beginStateWrite(this, dirtyKey, ttl);
    }

    /**
     * 只有本轮仍持有租约时，才允许把短期记忆标记为可复用。
     *
     * @param dirtyKey 待提交标记的 Redis 键名
     */
    public void finishStateWrite(String dirtyKey) {
        service.finishStateWrite(this, dirtyKey);
    }

    /** 返回锁的 Redis 键名。 */
    public String key() {
        return key;
    }

    /** 返回本次持有的随机令牌。 */
    public String token() {
        return token;
    }

    /** 返回用于日志与指标的可读描述。 */
    public String description() {
        return description;
    }

    /**
     * 释放锁：先停续期，再用 Lua 校验 token 后删除键。
     *
     * <p>幂等，重复调用无副作用。释放失败只记录日志与指标，不向上抛——
     * 释放路径通常在 {@code finally} / {@code doFinally} 里，抛异常会盖掉真正的业务异常。
     */
    public void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        // 顺序不能反：先停续期再删键。若先删键，续期任务可能刚好在中间把过期时间写回去，
        // 让一把本该消失的锁复活。
        if (renewal != null) {
            renewal.stop();
        }
        service.releaseKey(key, token, description);
    }

    /** 返回锁是否已释放。 */
    public boolean isReleased() {
        return released.get();
    }
}
