package com.ai.agentlearning;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Agent 学习工程的 Spring Boot 启动入口。 */
@SpringBootApplication
public class AgentLearningApplication {

    /** 启动 HTTP 服务并初始化已配置的 Spring Bean。 */
    public static void main(String[] args) {
        SpringApplication.run(AgentLearningApplication.class, args);
    }
}
