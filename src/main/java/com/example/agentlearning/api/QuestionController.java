package com.example.agentlearning.api;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import jakarta.annotation.Resource;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class QuestionController {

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
}
