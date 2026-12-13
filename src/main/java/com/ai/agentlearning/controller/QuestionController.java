package com.ai.agentlearning.controller;

import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;
import com.ai.agentlearning.service.ConversationService;
import jakarta.annotation.Resource;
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
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/** 问答 HTTP 入口；只负责请求校验、参数转换和业务服务委托。 */
@RestController
@RequestMapping("/api")
public class QuestionController {

    /** 对话业务服务；Controller 不直接依赖 Agent、Repository 或 Mapper。 */
    @Resource
    private ConversationService conversationService;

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
    public Flux<ServerSentEvent<Map<String, Object>>> ask(@RequestAttribute("subject") String userId,
            @Valid @RequestBody QuestionRequest request) {
        // 事件序列（含 start 帧）全部由业务层产出，HTTP 层只做协议包装：
        // 事件名与载荷都来自业务层，这里不做任何业务判断。
        /**
         * // ① 拿到 Flux<StreamChunk>
         *     .map(chunk -> ServerSentEvent...);    ② 逐个换成 Flux<ServerSentEvent>
         *map 的语义是：流的元素个数不变，只把每个元素换成另一种类型，由StreamChunk转为ServerSentEvent<Map<String, Object>>

         .event(chunk.event())   // SSE 的 event: 行 → "start" / "delta" / "done" / "error"
         .data(chunk.data())     // SSE 的 data: 行  → {"text":"好"}
         .build()                // 产出 ServerSentEvent 对象


         */
        // 唯一例外是 heartbeat：它是业务层的内部标记，不能作为业务事件下发，
        // 这里改写成 SSE 协议注释帧（以冒号开头），前端 EventSource 会自动忽略。
        return conversationService.askStream(userId, request)
                .map(chunk -> "heartbeat".equals(chunk.event())
                        ? ServerSentEvent.<Map<String, Object>>builder().comment("keep-alive").build()
                        : ServerSentEvent.<Map<String, Object>>builder()
                                .event(chunk.event())
                                .data(chunk.data())
                                .build());
    }

    /** 返回当前用户最近的会话摘要。 */
    @GetMapping("/sessions")
    public ConversationSessionsResponse sessions(@RequestAttribute("subject") String userId,
            @RequestParam(defaultValue = "50") int limit) {
        return conversationService.listSessions(userId, limit);
    }

    /** 按问答轮次分页读取会话历史。 */
    @GetMapping("/sessions/{sessionId}")
    public SessionHistoryResponse history(@RequestAttribute("subject") String userId,
            @PathVariable String sessionId,
            @RequestParam(required = false) Long beforeTurnId,
            @RequestParam(defaultValue = "50") int limit) {
        return conversationService.getHistory(userId, requireUuid(sessionId), beforeTurnId, limit);
    }

    /** 删除指定会话及其短期 AgentState。 */
    @DeleteMapping("/sessions/{sessionId}")
    public void deleteSession(@RequestAttribute("subject") String userId,
            @PathVariable String sessionId) {
        conversationService.deleteSession(userId, requireUuid(sessionId));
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
