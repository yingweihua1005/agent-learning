package com.ai.agentlearning.controller;

import com.ai.agentlearning.dto.AnswerResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.service.ConversationService;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 问答 HTTP 入口；只负责请求校验、参数转换和业务服务委托。
 *
 * <p>Controller 不做业务判断：事件名、载荷与会话 ID 生成全部由业务层产出，
 * 这里只把 {@code StreamChunk} 包成 {@code ServerSentEvent}。
 * 短期记忆的所有语义都在 service 与中间件链里——这样讲解时能清晰分层。
 */
@RestController
@RequestMapping("/api")
public class QuestionController {

    /** 对话业务服务；Controller 不直接依赖 Agent、Repository 或 Mapper。 */
    @Resource
    private ConversationService conversationService;

    /**
     * 非流式问答：等模型生成完整回答后一次性返回。
     *
     * @param request 提问请求
     * @return 会话标识与完整回答
     */
    @PostMapping("/ask")
    public AnswerResponse ask(@Valid @RequestBody QuestionRequest request) {
        return conversationService.ask(request);
    }

    /**
     * SSE 流式问答：把文本分片实时推给前端。
     *
     * <p>事件约定：{@code start}（带 sessionId）→ 若干 {@code delta}（正文分片）→
     * {@code done}（完整回答）或 {@code error}（已脱敏的失败原因）。
     *
     * @param request 提问请求
     * @return SSE 事件流
     */
    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> askStream(@Valid @RequestBody QuestionRequest request) {
        // 事件序列（含 start 帧）全部由业务层产出，HTTP 层只做协议包装：
        // 事件名与载荷都来自业务层，这里不做任何业务判断。
        return conversationService.askStream(request)
                .map(chunk -> ServerSentEvent.<Map<String, Object>>builder()
                        .event(chunk.event())
                        .data(chunk.data())
                        .build());
    }
}
