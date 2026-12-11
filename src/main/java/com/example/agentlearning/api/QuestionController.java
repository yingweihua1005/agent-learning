package com.example.agentlearning.api;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import jakarta.annotation.Resource;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/api")
public class QuestionController {

    /** SSE 连接最长保持时间：5 分钟，超时后由容器回调 onTimeout 收口。 */
    private static final long SSE_TIMEOUT_MS = 300_000L;

    @Resource
    private ReActAgent agent;


    @PostMapping("/ask")
    public AnswerResponse ask(@RequestBody QuestionRequest request) {
        if (request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        // 首次提问没有 sessionId 时才创建；同一会话后续请求复用调用方传来的 ID。
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = UUID.randomUUID().toString();
        }

        // call() 返回 Mono；此处 block() 等待一次模型调用完成，便于初学者看清调用顺序。
        // 同一聊天窗口复用 sessionId，AgentScope 就会加载该会话之前的对话上下文。
        RuntimeContext context = RuntimeContext.builder()
                .sessionId(sessionId)
                .build();
        Msg reply = agent.call(request.question(), context).block();
        if (reply == null || reply.getTextContent() == null) {
            throw new IllegalStateException("模型没有返回文本回答");
        }
        return new AnswerResponse(sessionId, reply.getTextContent());
    }

    /**
     * SSE 流式问答入口：把 AgentScope 的文本分片实时推给前端。
     * 事件约定：start（连接建立，带 sessionId）→ delta（正文分片）→ done（完整回答）；出错发 error。
     * 该方法只新增链路，不改动 /api/ask 的非流式实现。
     */
    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Object>> askStream(@RequestBody QuestionRequest request) {
        // 校验与会话语义保持和非流式 /api/ask 一致
        String question = request.question();
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        String sessionId = (request.sessionId() == null || request.sessionId().isBlank())
                ? UUID.randomUUID().toString() : request.sessionId();
        RuntimeContext context = RuntimeContext.builder().sessionId(sessionId).build();

        // 首帧立即下发响应头,前端尽快拿到 sessionId
        Flux<ServerSentEvent<Object>> start = Flux.just(
                ServerSentEvent.<Object>builder().event("start")
                        .data(Map.of("sessionId", sessionId)).build());

        // 只映射正文分片与最终结果;AgentResultEvent 自带完整回答,不需要 StringBuilder 累积
        Flux<ServerSentEvent<Object>> body = agent.streamEvents(question, context)
                .filter(e -> e instanceof TextBlockDeltaEvent || e instanceof AgentResultEvent)
                .map(e -> e instanceof TextBlockDeltaEvent delta
                        ? ServerSentEvent.<Object>builder().event("delta")
                        .data(Map.of("text", delta.getDelta())).build()
                        : ServerSentEvent.<Object>builder().event("done")
                        .data(doneData(sessionId, (AgentResultEvent) e)).build())
                .onErrorResume(e -> Flux.just(ServerSentEvent.<Object>builder()
                        .event("error").data(Map.of("message", String.valueOf(e.getMessage()))).build()));

        // 断开 / 超时 / 收口全部交给 Spring 的 Flux→SSE 桥接器
        return Flux.concat(start, body);
    }

    /** 构造 done 的 data:沿用原来的 {sessionId, answer} 结构,前端零改动。 */
    private static Map<String, String> doneData(String sessionId, AgentResultEvent event) {
        Msg result = event.getResult();
        return Map.of("sessionId", sessionId,
                "answer", result == null || result.getTextContent() == null ? "" : result.getTextContent());
    }


    /**
     * 发送一条命名 SSE 事件；写失败说明客户端已断开，此时取消上游生成。
     */
    private static void sendEvent(SseEmitter emitter, String name, Object payload,
            AtomicReference<Disposable> subscription) {
        try {
            emitter.send(SseEmitter.event().name(name).data(payload));
        } catch (IOException | IllegalStateException e) {
            cancelUpstream(subscription);
        }
    }

    /**
     * 取消模型订阅；订阅可能尚未赋值（同步完成/超时早于 subscribe 返回），所以先取再判空。
     */
    private static void cancelUpstream(AtomicReference<Disposable> subscription) {
        Disposable disposable = subscription.get();
        if (disposable != null) {
            disposable.dispose();
        }
    }

    /**
     * 幂等收口：超时回调和 Flux 终止回调可能并发到达，只允许一次 complete。
     */
    private static void completeOnce(SseEmitter emitter, AtomicBoolean finished) {
        if (finished.compareAndSet(false, true)) {
            emitter.complete();
        }
    }
}
