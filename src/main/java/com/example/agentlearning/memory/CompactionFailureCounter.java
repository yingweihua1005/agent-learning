package com.example.agentlearning.memory;

import jakarta.annotation.Resource;
import java.time.Duration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 会话内压缩的连续失败计数（跨实例共享）。
 *
 * <p>压缩是有副作用的写操作：摘要调用失败、无收益（摘要不比原文短）或返回占位串时，
 * 本组件累加失败次数；连续失败达到阈值后由守卫中间件熔断本会话的自动压缩，
 * 避免每轮都白跑一次模型调用。计数放 Redis 而非 JVM，是因为多 Pod 下同一会话可能
 * 落在不同实例，本地计数会让熔断语义失真。
 *
 * <p>每次累加都刷新 TTL，空闲会话的计数到期自动清零，防止一次偶发失败永久熔断。
 */
@Component
public class CompactionFailureCounter {

    /** Redis 操作模板：计数键跨 Pod 共享。 */
    @Resource
    private StringRedisTemplate redis;

    /**
     * 读取当前连续失败次数；键不存在或已过期返回 0。
     *
     * @param sessionId 会话标识
     * @return 连续失败次数
     */
    public long get(String sessionId) {
        String value = redis.opsForValue().get(MemoryRedisKeys.compactionFailures(sessionId));
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            // 键被外部写坏时按 0 处理，不因计数异常阻断主对话链路。
            return 0L;
        }
    }

    /**
     * 失败次数加一，并刷新 TTL。
     *
     * @param sessionId 会话标识
     * @param ttl       计数的存活时长，覆盖一个压缩冷却窗口
     * @return 累加后的连续失败次数
     */
    public long increment(String sessionId, Duration ttl) {
        String key = MemoryRedisKeys.compactionFailures(sessionId);
        Long value = redis.opsForValue().increment(key);
        redis.expire(key, ttl);
        return value == null ? 1L : value;
    }

    /**
     * 压缩成功提交后清零：一次成功即证明链路恢复，不必等到 TTL 到期。
     *
     * @param sessionId 会话标识
     */
    public void reset(String sessionId) {
        redis.delete(MemoryRedisKeys.compactionFailures(sessionId));
    }
}
