package com.ai.agentlearning.service;

import com.ai.agentlearning.dto.AnswerResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.StreamChunk;
import reactor.core.publisher.Flux;

/** 对话业务服务接口；Controller 只依赖该接口，不直接访问 Agent 或数据库。 */
public interface ConversationService {

    /**
     * 以流式方式执行一轮问答。
     *
     * <p>会话 ID 的生成、事件序列的编排、成功轮次的落库都在本方法返回的事件流里完成，
     * 因此 Controller 不需要任何业务判断。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 本轮事件流；首元素是带 sessionId 的 {@code start} 事件，订阅后才会发起模型调用
     */
    Flux<StreamChunk> askStream(QuestionRequest request);

    /**
     * 非流式执行一轮问答：等模型生成完整回答后一次性返回。
     *
     * <p>内部仍复用 {@link #askStream} 的同一条链路（同一份短期记忆、同一处落库），
     * 只是把事件流收口成最终回答，避免维护两套问答实现。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 会话标识与完整回答
     */
    AnswerResponse ask(QuestionRequest request);
}
