package com.ai.agentlearning.entity;

/** 一次执行的不可变凭证。重试复用业务轮次 ID，执行次数必须递增。 */
public record TurnExecution(String sessionId, String turnId, int attemptNo) {
    public static TurnExecution of(Turn row) {
        return new TurnExecution(row.getSessionId(), row.getTurnId(), row.getAttemptNo());
    }
}
