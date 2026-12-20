package com.ai.agentlearning.knowledge;

import java.util.List;
import reactor.core.publisher.Mono;

/** 身份和追踪号来自本次运行上下文。知识平台以注册客户端鉴权，不向平台转发个人账号。 */
public interface RagSearchClient {
    Mono<List<KnowledgeDocument>> search(String query, String userId, String turnId);
}
