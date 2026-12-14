package com.ai.agentlearning.config;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import redis.clients.jedis.JedisPooled;

/**
 * 短期记忆的基础设施装配：Redis 连接池、AgentState 存储、配置属性。
 *
 * <p>会话状态（最近几轮原文 + 压缩摘要消息）由 {@link RedisAgentStateStore} 整体序列化进
 * 同一个 Redis key：{@code 前缀 + userId + "/" + sessionId + ":agent_state"}。
 * 本分支用 FIXED_USER_ID 单租户讲解，userId 段固定，键空间仍按 sessionId 隔离。
 */
@Configuration
@EnableConfigurationProperties(MemoryProperties.class)
public class MemoryConfiguration {

    /**
     * Jedis 连接池：AgentScope 的 RedisAgentStateStore 与压缩失败计数共用同一 Redis 实例。
     *
     * @param properties 短期记忆配置，提供 Redis 连接地址
     * @return Jedis 连接池；应用关闭时由 Spring 调用 close 释放
     */
    @Bean(destroyMethod = "close")
    JedisPooled agentJedis(MemoryProperties properties) {
        return new JedisPooled(properties.getRedisUrl());
    }

    /**
     * AgentState 存储：短期记忆热状态的唯一落点，用 {@link TtlAgentStateStore} 包一层。
     *
     * <p><b>为什么要包一层</b>：SDK 的 {@link RedisAgentStateStore} 只写状态、从不设置过期时间，
     * 实测写入后状态键、版本键、索引键的 TTL 恒为 {@code -1}。这意味着
     * {@code agent.memory.state-idle-ttl-hours} 没有消费方，热状态永不因空闲过期，
     * 冷启动恢复（{@code ContextRecoveryMiddleware}）在真实运行中几乎不会触发。
     * 装饰器在每次读写后续期，让「真正空闲超过 TTL 的会话自动消失」成为可能，
     * 冷恢复才有了真实的触发场景。
     *
     * <p>keyPrefix 同时传给底层存储和装饰器：装饰器靠它拼出同一批键来续期，
     * 两处不一致会导致续期落到不存在的键上——而 {@code EXPIRE} 对不存在的键是空操作，
     * 不会报错，问题会以「TTL 仍然恒为 -1」的形式静默存在。
     *
     * <p>返回类型声明为 {@link AgentStateStore} 接口而非具体实现：Agent 只依赖
     * 「能按会话存取状态」这件事，装饰器对上层完全透明。
     *
     * @param jedis         Redis 连接池
     * @param properties    短期记忆配置，提供状态键前缀与空闲过期时长
     * @param meterRegistry 指标注册中心，用于记录续期失败次数
     * @return 带滑动空闲过期的 AgentScope 状态存储
     * @throws IllegalArgumentException 空闲过期时长非正
     */
    @Bean
    AgentStateStore agentStateStore(JedisPooled jedis, MemoryProperties properties,
            MeterRegistry meterRegistry) {
        String keyPrefix = properties.getStateKeyPrefix();
        RedisAgentStateStore redisStore = RedisAgentStateStore.builder()
                .jedisClient(jedis)
                .keyPrefix(keyPrefix)
                .build();
        // 小时转秒：Redis 的 EXPIRE 以秒为最小粒度，配置用小时是为了与业务语义对齐。
        return new TtlAgentStateStore(redisStore, jedis, keyPrefix,
                properties.getStateIdleTtlHours() * 3600L, meterRegistry);
    }
}
