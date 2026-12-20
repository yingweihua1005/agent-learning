package com.ai.agentlearning.agent.delegation;

/** 领域查询的状态与整轮问答是否提交成功是两个维度。部分失败仍然可以给用户有效答复。 */
public enum AgentStatus {
    COMPLETED, NEED_INPUT, NOT_FOUND, DENIED, UNAVAILABLE, TIMEOUT, FAILED
}
