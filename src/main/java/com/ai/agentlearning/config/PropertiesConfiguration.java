package com.ai.agentlearning.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 注册强类型配置，供 Spring 依赖注入使用。
 *
 * <p>{@code MemoryProperties} 由 {@link MemoryConfiguration} 就近注册：它与 Redis 状态存储
 * 的装配强相关，放在一起能看清「这套配置撑起哪套基础设施」。
 */
@Configuration
@EnableConfigurationProperties(AgentProperties.class)
public class PropertiesConfiguration {
}
