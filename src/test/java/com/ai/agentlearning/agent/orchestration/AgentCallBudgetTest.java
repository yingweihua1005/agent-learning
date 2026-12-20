package com.ai.agentlearning.agent.orchestration;

import static org.junit.jupiter.api.Assertions.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class AgentCallBudgetTest {
    @Test void simultaneousCallsShareTheLimitAndReleasingDoesNotResetTotal() {
        var budget = new AgentCallBudget(3, 2, 100);
        long accepted = IntStream.range(0, 30).parallel()
                .filter(i -> budget.acquire("order_agent", "任务" + i) == null).count();
        assertEquals(2, accepted);
        budget.release();
        assertNull(budget.acquire("ticket_agent", "查工单"));
        budget.release();
        assertNotNull(budget.acquire("ticket_agent", "下一个任务"));
    }

    @Test void noRepeatedTaskAndNoExceededTokenBudgetEvenAcrossAgents() {
        var budget = new AgentCallBudget(6, 2, 100);
        assertNull(budget.acquire("order_agent", "查订单"));
        budget.release();
        assertNotNull(budget.acquire("order_agent", "查订单"));
        assertNull(budget.acquire("ticket_agent", "查订单"));
        assertTrue(budget.reserveTokens(60));
        assertFalse(budget.reserveTokens(41));
        assertTrue(budget.reserveTokens(40));
    }
}
