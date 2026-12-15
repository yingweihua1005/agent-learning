package com.ai.agentlearning;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 应用入口。
 *
 * <p>开启 {@code @EnableScheduling} 是为了 {@code MemoryWorker} 的两个定时任务：
 * 蒸馏与索引任务的轮询、事件到期与审计日志的清理。它们不依赖任何请求，
 * 长期记忆关闭时也照常运行（只是没有任务可领）。
 */
@SpringBootApplication
@EnableScheduling
public class AgentLearningApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentLearningApplication.class, args);
    }
}
