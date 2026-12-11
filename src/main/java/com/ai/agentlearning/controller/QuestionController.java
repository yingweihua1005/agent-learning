package com.ai.agentlearning.controller;

import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;
import com.ai.agentlearning.dto.StreamChunk;
import com.ai.agentlearning.dto.StreamSession;
import com.ai.agentlearning.service.ConversationService;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/** 问答 HTTP 入口；只负责请求校验、参数转换和业务服务委托。 */
@RestController
@RequestMapping("/api")
public class QuestionController {

    /** 对话业务服务；Controller 不直接依赖 Agent、Repository 或 Mapper。 */
    private final ConversationService conversationService;

    /** 通过构造器注入对话业务服务。 */
    public QuestionController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    /**
     * 流式回答一轮问题；首次请求不传 sessionId 时由业务服务创建会话。
     *
     * <p>事件约定：{@code start}（带 sessionId）→ 若干 {@code delta}（正文分片）→
     * {@code done}（完整回答）或 {@code error}（已脱敏的失败原因）。
     *
     * <p>{@code askStream} 抛出的异常发生在响应头发出之前，因此会话不存在、参数非法等
     * 前置失败仍由 {@code ApiExceptionHandler} 转成 404/400；只有模型生成阶段的失败
     * 才会变成流内的 {@code error} 事件。
     *
     * @param request 提问请求
     * @return SSE 事件流
     */
    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> ask(@Valid @RequestBody QuestionRequest request) {
        StreamSession session = conversationService.askStream(request);
        // start 帧由 Controller 直接拼装：它不属于业务事件，只为让响应头和 sessionId
        // 尽早到达前端，避免模型首字较慢时客户端长时间收不到任何字节。
        Flux<ServerSentEvent<Map<String, Object>>> start = Flux.just(ServerSentEvent.<Map<String, Object>>builder()
                .event("start")
                .data(Map.of("sessionId", session.sessionId()))
                .build());
        Flux<ServerSentEvent<Map<String, Object>>> body = session.chunks()
                .map(QuestionController::toServerSentEvent);
        return Flux.concat(start, body);
    }

    /** 把业务事件包装成 SSE 帧；事件名与载荷都来自业务层，HTTP 层不做业务判断。 */
    private static ServerSentEvent<Map<String, Object>> toServerSentEvent(StreamChunk chunk) {
        return ServerSentEvent.<Map<String, Object>>builder()
                .event(chunk.event())
                .data(chunk.data())
                .build();
    }

    /** 返回当前用户最近的会话摘要。 */
    @GetMapping("/sessions")
    public ConversationSessionsResponse sessions(@RequestParam(defaultValue = "50") int limit) {
        return conversationService.listSessions(limit);
    }

    /** 按问答轮次分页读取会话历史。 */
    @GetMapping("/sessions/{sessionId}")
    public SessionHistoryResponse history(
            @PathVariable String sessionId,
            @RequestParam(required = false) Long beforeTurnId,
            @RequestParam(defaultValue = "50") int limit) {
        return conversationService.getHistory(requireUuid(sessionId), beforeTurnId, limit);
    }

    /** 删除指定会话及其短期 AgentState。 */
    @DeleteMapping("/sessions/{sessionId}")
    public void deleteSession(@PathVariable String sessionId) {
        conversationService.deleteSession(requireUuid(sessionId));
    }

    /** 校验会话标识格式，并转换为标准 UUID 字符串。 */
    private String requireUuid(String sessionId) {
        try {
            return UUID.fromString(sessionId).toString();
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("sessionId 格式无效");
        }
    }
}
