package com.ai.agentlearning.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.config.RollingSummaryProperties;
import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.entity.TurnExecution;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.token.TokenCounter;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class RollingSummaryTest {

    private final ConversationSessionRepository sessions = mock(ConversationSessionRepository.class);
    private final TurnRepository turns = mock(TurnRepository.class);
    private final Model model = mock(Model.class);
    private final SessionLock lock = mock(SessionLock.class);
    private RollingSummary service;

    @BeforeEach
    void setUp() throws Exception {
        var budget = new TokenBudgetProperties(true, 600, 240, "cl100k_base");
        var counter = new TokenCounter();
        Field field = TokenCounter.class.getDeclaredField("properties");
        field.setAccessible(true);
        field.set(counter, budget);
        counter.init();

        // 生产代码用 @Resource 字段注入，这里用反射按字段名注入 mock，保持与被测类一致。
        service = new RollingSummary();
        setField(service, "sessions", sessions);
        setField(service, "turns", turns);
        setField(service, "model", model);
        setField(service, "counter", counter);
        setField(service, "budget", budget);
        setField(service, "memory",
                new MemoryProperties("redis://localhost:6379", Duration.ofHours(48), 2));
        setField(service, "settings",
                new RollingSummaryProperties(true, 64, 8, Duration.ofSeconds(1), 3, Duration.ofHours(1)));
        setField(service, "metrics", new SimpleMeterRegistry());
        Turn recent = turn(12, "最近的问题");
        Turn old = turn(9, "订单 3008，预算 3 万。" + "需要给出进一步说明。".repeat(30));
        when(turns.findRecentSucceeded("s", 2, 2)).thenReturn(List.of(recent, old));
        when(turns.findSummaryBatch("s", 2, 9, 8)).thenReturn(List.of(old));
        when(lock.isOwner()).thenReturn(true);
    }

    @Test
    void advancesOnlyThroughTheCoveredSuccessfulTurns() {
        var old = new ConversationSummary("用户在咨询退款。", 2, 0, null);
        var expected = new ConversationSummary("退款订单 3008，预算 3 万。", 9, 0, null);
        when(model.stream(any(), any(), any())).thenReturn(Flux.just(response(expected.text())));
        when(sessions.saveSummary("u", new TurnExecution("s", "active", 2), 2, expected)).thenReturn(true);

        assertEquals(expected, service.refresh("u", new TurnExecution("s", "active", 2), old, lock).block());
        verify(sessions).saveSummary("u", new TurnExecution("s", "active", 2), 2, expected);
    }

    @Test
    void keepsPreviousSummaryAndCursorOnModelFailure() {
        var old = new ConversationSummary("用户在咨询退款。", 2, 0, null);
        var failure = new ConversationSummary(old.text(), 2, 1, null);
        when(model.stream(any(), any(), any())).thenReturn(Flux.error(new IllegalStateException()));

        assertEquals(old, service.refresh("u", new TurnExecution("s", "active", 2), old, lock).block());
        verify(sessions).saveSummary("u", new TurnExecution("s", "active", 2), 2, failure);
    }

    @Test
    void leaseLossPreventsCheckpointWrite() {
        var old = new ConversationSummary("用户在咨询退款。", 2, 0, null);
        when(model.stream(any(), any(), any())).thenReturn(Flux.just(response("退款订单 3008。")));
        when(lock.isOwner()).thenReturn(true, false);

        assertEquals(old, service.refresh("u", new TurnExecution("s", "active", 2), old, lock).block());
        verifyNoInteractions(sessions);
    }

    /** 按字段名把 mock 注入被测对象的 @Resource 字段。 */
    private void setField(Object target, String name, Object value) throws Exception {
        Field field = RollingSummary.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private Turn turn(long id, String answer) {
        Turn turn = new Turn();
        turn.setId(id);
        turn.setUserMessage("我的订单怎么样？");
        turn.setAnswer(answer);
        return turn;
    }

    private ChatResponse response(String text) {
        return new ChatResponse("test", List.of(TextBlock.builder().text(text).build()), null, null, "stop");
    }
}
