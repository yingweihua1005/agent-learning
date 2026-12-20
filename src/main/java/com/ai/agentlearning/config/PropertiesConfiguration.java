package com.ai.agentlearning.config;

import com.ai.agentlearning.observability.DiagnosticSettings;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 注册强类型配置，供 Spring 依赖注入使用。 */
@Configuration
@EnableConfigurationProperties({DiagnosticSettings.class, AgentProperties.class, TokenBudgetProperties.class, RollingSummaryProperties.class, McpProperties.class})
public class PropertiesConfiguration {
}
