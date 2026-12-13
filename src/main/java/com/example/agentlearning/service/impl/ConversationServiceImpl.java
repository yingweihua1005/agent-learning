package com.example.agentlearning.service.impl;

import com.example.agentlearning.memory.ConversationTurn;
import com.example.agentlearning.memory.ConversationTurnMapper;
import com.example.agentlearning.service.ConversationService;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/**
 * 会话问答服务实现：设置会话身份、发起流式问答、把成功轮次落库。
 *
 * <p>落库的 conversation_turn 表是冷启动恢复中间件的事实源：Redis 热状态丢失时，
 * 由 ContextRecoveryMiddleware 从这些 SUCCEEDED 轮次重建 AgentState。
 * 本类不参与压缩——压缩由 GuardedCompactionMiddleware 在每轮推理前完成并写回同一个 Redis key。
 */
@Service
public class ConversationServiceImpl implements ConversationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationServiceImpl.class);

    /** Agent 实例：内部已挂载 Redis stateStore 与短期记忆中间件链。 */
    @Resource
    private ReActAgent agent;
    /** 轮次 Mapper：写入 SUCCEEDED 轮次供冷恢复。 */
    @Resource
    private ConversationTurnMapper turnMapper;

    /**
     * 发起流式问答，并在成功结果事件到来时落库已完成轮次。
     *
     * <p>doOnNext 只在 AgentResultEvent（成功最终结果）处落库，失败/取消不发该事件，
     * 因此不会把半轮问答写进事实源。落库失败只告警，不打断已经生成的回答。
     *
     * @param sessionId 会话标识
     * @param question  本轮提问
     * @return AgentScope 事件流
     */
    @Override
    public Flux<AgentEvent> stream(String sessionId, String question) {
        RuntimeContext context = RuntimeContext.builder()
                .userId(FIXED_USER_ID)
                .sessionId(sessionId)
                .build();
        return agent.streamEvents(question, context)
                .doOnNext(event -> {
                    if (event instanceof AgentResultEvent result) {
                        saveSucceededTurn(sessionId, question, result);
                    }
                });
    }

    /**
     * 把一个成功轮次写入 conversation_turn，状态为 SUCCEEDED。
     *
     * @param sessionId 会话标识
     * @param question  用户提问
     * @param result    成功结果事件，提供最终回答
     */
    private void saveSucceededTurn(String sessionId, String question, AgentResultEvent result) {
        var msg = result.getResult();
        String answer = msg == null || msg.getTextContent() == null ? "" : msg.getTextContent();
        ConversationTurn turn = new ConversationTurn();
        turn.setTurnId(UUID.randomUUID().toString());
        turn.setSessionId(sessionId);
        turn.setUserMessage(question);
        turn.setAnswer(answer);
        turn.setStatus("SUCCEEDED");
        turn.setCreatedAt(LocalDateTime.now());
        turn.setFinishedAt(LocalDateTime.now());
        try {
            turnMapper.insert(turn);
        } catch (RuntimeException error) {
            // 落库失败只告警：回答已经生成，不能因事实源写入失败而让本轮对话报错。
            LOGGER.warn("成功轮次落库失败，冷恢复将少一轮历史：session={} err={}",
                    sessionId, error.getClass().getSimpleName());
        }
    }
}
