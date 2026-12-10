package com.ai.agentlearning.agent;

/** 从持久化轮次恢复 Agent 短期上下文时使用的文本消息。 */
public record AgentContextMessage(String role, String content) {
}
