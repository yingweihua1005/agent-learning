package com.ai.agentlearning.dto;

import reactor.core.publisher.Flux;

/**
 * 一次流式问答的已定会话标识与事件流。
 *
 * <p>之所以要把 sessionId 从 Flux 里单独拆出来：会话创建、RUNNING 轮次落库、短期状态恢复
 * 这三步必须在发出第一个 SSE 帧之前同步完成，否则一旦失败，响应头已经是 200，
 * 客户端只能收到一个 {@code error} 帧，丢失「会话不存在」与「生成失败」的 HTTP 语义差异。
 * 因此业务层先同步做完前置工作，再把 {@code sessionId} 和事件流一起交给 Controller。
 *
 * @param sessionId 服务端最终确定的会话标识；首次提问时由服务端生成
 * @param chunks    本轮问答的事件流；订阅后才会真正发起模型调用
 */
public record StreamSession(String sessionId, Flux<StreamChunk> chunks) {
}
