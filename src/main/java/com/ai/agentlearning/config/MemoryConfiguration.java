package com.ai.agentlearning.config;

import com.ai.agentlearning.agent.OwnedStateStore;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import redis.clients.jedis.JedisPooled;

/** 创建 Redis 客户端和带空闲过期时间的 AgentScope 状态存储。 */
@Configuration
@EnableConfigurationProperties({MemoryProperties.class, ConcurrencyProperties.class})
public class MemoryConfiguration {

    /** 创建 Redis 连接池，并在应用关闭时由 Spring 释放资源。 */
    @Bean(destroyMethod = "close")
    JedisPooled agentJedis(MemoryProperties properties) {
        JedisPooled jedis = new JedisPooled(properties.redisUrl());
        // Redis 不可用时让应用启动失败，避免接口看似可用、实际却无法保存会话状态。
        jedis.ping();
        return jedis;
    }

    /**
     * 为 AgentScope 的 Redis 存储增加活跃会话空闲时间续期。
     * 固定键前缀用于隔离本应用与 Redis 中其他业务的数据。
     */
    @Bean
    OwnedStateStore agentStateStore(JedisPooled jedis, MemoryProperties properties) {
        String keyPrefix = "agent-learning:state:";
        RedisAgentStateStore redisStore = RedisAgentStateStore.builder()
                .jedisClient(jedis)
                .keyPrefix(keyPrefix)
                .build();
        return new TtlAgentStateStore(redisStore, jedis, keyPrefix,
                properties.stateTtl().toSeconds());
    }
}
