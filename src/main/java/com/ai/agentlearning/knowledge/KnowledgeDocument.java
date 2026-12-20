package com.ai.agentlearning.knowledge;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** 只投影检索返回的公开字段，不把服务端的其他元数据交给模型。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record KnowledgeDocument(String id, String title, String section, String excerpt,
                                Double score, String category) {}
