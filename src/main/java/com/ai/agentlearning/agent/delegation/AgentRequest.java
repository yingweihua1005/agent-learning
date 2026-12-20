package com.ai.agentlearning.agent.delegation;

import java.time.Instant;

/**
 * 委派时生成的内部信封。只允许主模型填写 message，身份、轮次和截止时间由服务端提供。
 * 父会话 ID 仅作内部关联，子 Agent 以 taskId 为独立会话，不向模型序列化整个信封。
 */
public record AgentRequest(String taskId, String userId, String sessionId, String turnId,
                           String agentId, String message, Instant deadline) {}
