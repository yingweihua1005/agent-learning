package com.ai.agentlearning.knowledge;

/** 工具只返回状态。知识片段由中间件注入本轮推理，避免作为工具原文进入历史。 */
public enum KnowledgeResult {
    FOUND, EMPTY, TIMEOUT, UNAVAILABLE, LIMIT, SKIP, INVALID
}
