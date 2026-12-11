package com.ai.agentlearning.dto;

import java.util.Map;

/**
 * 流式问答推给前端的一个 SSE 事件载荷。
 *
 * <p>由 {@code ConversationServiceImpl.askStream} 产生，Controller 只负责把它包成
 * {@code ServerSentEvent}，不在 HTTP 层再做业务判断。事件名与 data 约定：
 * <ul>
 *   <li>{@code start}  —— {@code {sessionId}}，首帧，仅用于尽早下发响应头</li>
 *   <li>{@code delta}  —— {@code {text}}，正文分片</li>
 *   <li>{@code done}   —— {@code {sessionId, answer}}，完整回答，用于前端最终对齐</li>
 *   <li>{@code error}  —— {@code {message, retryable}}，已脱敏的失败原因与重试建议</li>
 *   <li>{@code heartbeat} —— 内部标记，由 Controller 写成 SSE 注释帧，不下发业务数据</li>
 * </ul>
 *
 * @param event 事件名
 * @param data  事件载荷；用 Map 而非固定字段，是因为各类事件的字段集合不同，心跳不带业务数据
 */
public record StreamChunk(String event, Map<String, Object> data) {
}
