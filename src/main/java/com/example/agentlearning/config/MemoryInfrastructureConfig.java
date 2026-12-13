package com.example.agentlearning.config;

import com.example.agentlearning.memory.MemoryProperties;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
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
public class MemoryInfrastructureConfig {

    /**
     * Jedis 连接池：AgentScope 的 RedisAgentStateStore 与失败计数共用同一 Redis 实例。
     */
    @Bean(destroyMethod = "close")
    JedisPooled agentJedis(MemoryProperties properties) {
        return new JedisPooled(properties.getRedisUrl());
    }

    /**
     * AgentState 存储：短期记忆热状态的唯一落点。
     *
     * <p>keyPrefix 与讲解用的键名一致；版本 CAS 与索引键由 AgentScope 的 Redis 扩展内部维护。
     */
    @Bean
    RedisAgentStateStore agentStateStore(JedisPooled jedis, MemoryProperties properties) {
        return RedisAgentStateStore.builder()
                .jedisClient(jedis)
                .keyPrefix(properties.getStateKeyPrefix())
                .build();
    }
}
