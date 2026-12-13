package com.example.agentlearning.api;

import com.example.agentlearning.service.ConversationService;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import jakarta.annotation.Resource;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 问答入口：非流式与 SSE 流式两种接口，都走 {@link ConversationService}。
 *
 * <p>Controller 只负责 HTTP 协议层（会话 ID 生成、SSE 事件映射），
 * 短期记忆的所有语义都在 service 与中间件链里——这样讲解时能清晰分层。
 */
@RestController
@RequestMapping("/api")
public class QuestionController {

    /** 会话问答服务：封装身份、落库与中间件链调用。 */
    @Resource
    private ConversationService conversationService;

    /**
     * 非流式问答：等模型生成完整回答后一次性返回。
     */
    @PostMapping("/ask")
    public AnswerResponse ask(@RequestBody QuestionRequest request) {
        if (request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        String sessionId = resolveSessionId(request.sessionId());
        // 从事件流里取最终结果事件；service 会在该事件处完成轮次落库。
        AgentResultEvent result = conversationService.stream(sessionId, request.question())
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .blockLast();
        Msg answer = result == null ? null : result.getResult();
        if (answer == null || answer.getTextContent() == null) {
            throw new IllegalStateException("模型没有返回文本回答");
        }
        return new AnswerResponse(sessionId, answer.getTextContent());
    }

    /**
     * SSE 流式问答：把文本分片实时推给前端。
     * 事件约定：start（带 sessionId）→ delta（正文分片）→ done（完整回答）；出错发 error。
     */
    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Object>> askStream(@RequestBody QuestionRequest request) {
        String question = request.question();
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        String sessionId = resolveSessionId(request.sessionId());

        Flux<ServerSentEvent<Object>> start = Flux.just(
                ServerSentEvent.<Object>builder().event("start")
                        .data(Map.of("sessionId", sessionId)).build());

        Flux<ServerSentEvent<Object>> body = conversationService.stream(sessionId, question)
                .filter(e -> e instanceof TextBlockDeltaEvent || e instanceof AgentResultEvent)
                .map(e -> e instanceof TextBlockDeltaEvent delta
                        ? ServerSentEvent.<Object>builder().event("delta")
                        .data(Map.of("text", delta.getDelta())).build()
                        : ServerSentEvent.<Object>builder().event("done")
                        .data(doneData(sessionId, (AgentResultEvent) e)).build())
                .onErrorResume(e -> Flux.just(ServerSentEvent.<Object>builder()
                        .event("error").data(Map.of("message", String.valueOf(e.getMessage()))).build()));

        return Flux.concat(start, body);
    }

    /** 首次提问才生成会话 ID；同一会话复用调用方传来的 ID 以共享短期记忆。 */
    private static String resolveSessionId(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
    }

    /** 构造 done 事件的 data：沿用 {sessionId, answer} 结构，前端零改动。 */
    private static Map<String, String> doneData(String sessionId, AgentResultEvent event) {
        Msg result = event.getResult();
        return Map.of("sessionId", sessionId,
                "answer", result == null || result.getTextContent() == null ? "" : result.getTextContent());
    }
}
