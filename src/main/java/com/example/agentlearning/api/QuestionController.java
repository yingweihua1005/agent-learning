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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

@RestController
@RequestMapping("/api")
public class QuestionController {

    /** SSE 连接最长保持时间：5 分钟，超时后由容器回调 onTimeout 收口。 */
    private static final long SSE_TIMEOUT_MS = 300_000L;

    @Resource
    private ReActAgent agent;

    private final ReActAgent streamingAgent;

    /**
     * 构造器只注入流式 Agent；原有的 @Resource agent 字段保持不动，/api/ask 仍然走它。
     */
    public QuestionController(@Qualifier("streamingAgent") ReActAgent streamingAgent) {
        this.streamingAgent = streamingAgent;
    }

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
    public SseEmitter askStream(@RequestBody QuestionRequest request) {
        // 与非流式接口保持同样的入参语义：question 必填，sessionId 缺省时新建。
        String question = request.question();
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = UUID.randomUUID().toString();
        }
        // Lambda 中要用会话 ID，先固化引用；上面那段可变赋值不能直接被捕获。
        final String resolvedSessionId = sessionId;

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicReference<Disposable> subscription = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        StringBuilder answer = new StringBuilder();
        AtomicReference<String> finalAnswer = new AtomicReference<>();

        // 客户端断开或超时后取消上游订阅，避免模型继续生成无人接收的 token。
        emitter.onError(throwable -> cancelUpstream(subscription));
        emitter.onTimeout(() -> {
            cancelUpstream(subscription);
            completeOnce(emitter, finished);
        });

        // 先发 start 让响应头立即下发；否则模型首字很慢时客户端会一直等不到 SSE 连接建立。
        sendEvent(emitter, "start", Map.of("sessionId", resolvedSessionId), subscription);

        RuntimeContext context = RuntimeContext.builder()
                .sessionId(resolvedSessionId)
                .build();
        Disposable disposable = streamingAgent.streamEvents(question, context)
                .doOnNext(event -> {
                    if (event instanceof TextBlockDeltaEvent delta && delta.getDelta() != null) {
                        // 只把正文分片推给前端：推理、工具调用等事件不暴露，保持与 /api/ask 的回答语义一致。
                        answer.append(delta.getDelta());
                        sendEvent(emitter, "delta", Map.of("text", delta.getDelta()), subscription);
                    } else if (event instanceof AgentResultEvent result
                            && result.getResult() != null
                            && result.getResult().getTextContent() != null) {
                        // 兜底：若模型服务端忽略了 stream 参数而没有产生分片，用最终完整结果补上。
                        finalAnswer.set(result.getResult().getTextContent());
                    }
                })
                .subscribe(
                        ignored -> { },
                        error -> {
                            // error 与 done 互斥，finished 保证只发一次终止帧。
                            sendEvent(emitter, "error",
                                    Map.of("message", error.getMessage() == null ? "" : error.getMessage()),
                                    subscription);
                            completeOnce(emitter, finished);
                        },
                        () -> {
                            String text = answer.length() > 0 ? answer.toString() : finalAnswer.get();
                            sendEvent(emitter, "done",
                                    Map.of("sessionId", resolvedSessionId, "answer", text == null ? "" : text),
                                    subscription);
                            completeOnce(emitter, finished);
                        });
        subscription.set(disposable);
        return emitter;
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
