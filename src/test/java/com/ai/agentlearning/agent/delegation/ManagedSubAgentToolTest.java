package com.ai.agentlearning.agent.delegation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ai.agentlearning.agent.orchestration.AgentCallBudget;
import com.ai.agentlearning.agent.sub.DomainAgentFactory;
import com.ai.agentlearning.agent.sub.order.OrderAgent;
import com.ai.agentlearning.memory.MemoryRun;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ManagedSubAgentToolTest {
    private final AgentCallBudget budget = new AgentCallBudget(3, 1, 1000);
    private final DomainAgentFactory factory = mock(DomainAgentFactory.class);

    private ManagedSubAgentTool tool(List<AgentTool> tools) {
        return new ManagedSubAgentTool(OrderAgent.DOMAIN, tools, factory, Duration.ofSeconds(10),
                new SimpleMeterRegistry());
    }

    private ToolCallParam request(Map<String, Object> args) {
        var context = RuntimeContext.builder().userId("account").sessionId("parent")
                .agentState(AgentState.builder().build())
                .put(MemoryRun.KEY, new MemoryRun("account", "问题", "turn1", 1))
                .put(AgentCallBudget.KEY, budget).build();
        return ToolCallParam.builder().runtimeContext(context).input(args).build();
    }

    @Test void cancellationInterruptsOnlyTheChildAndFreesThePermit() {
        var child = mock(ReActAgent.class);
        when(factory.create(eq(OrderAgent.DOMAIN), any(Toolkit.class))).thenReturn(child);
        when(child.call(eq("查列表"), any(RuntimeContext.class))).thenReturn(Mono.never());
        var query = mock(AgentTool.class);
        when(query.getName()).thenReturn("client__list_orders");
        var target = tool(List.of(query));
        StepVerifier.create(target.callAsync(request(Map.of("message","查列表"))))
                .then(() -> assertEquals("PARALLEL_LIMIT", budget.acquire("ticket_agent", "另一个请求")))
                .thenCancel().verify(Duration.ofSeconds(2));
        var captured = ArgumentCaptor.forClass(RuntimeContext.class);
        verify(child).interrupt(captured.capture());
        RuntimeContext childContext = captured.getValue();
        assertEquals("account", childContext.getUserId());
        assertNotEquals("parent", childContext.getSessionId());
        assertNull(childContext.get(MemoryRun.KEY));
        assertEquals("turn1", childContext.get("turnId"));
        assertNull(budget.acquire("ticket_agent", "另一个请求"));
    }

    @Test void rejectsIdentityInjectionAndHandlesMissingMcpWithoutChildInference() {
        var target = tool(List.of());
        assertTrue(text(target.callAsync(request(Map.of("message","查列表", "userId","other"))))
                .contains("INVALID_ARGUMENTS"));
        assertTrue(text(target.callAsync(request(Map.of("message","查列表")))).contains("UNAVAILABLE"));
        assertTrue(text(target.callAsync(ToolCallParam.builder().input(Map.of("message","查列表")).build()))
                .contains("DENIED"));
        verifyNoInteractions(factory);
    }

    private static String text(Mono<ToolResultBlock> reply) {
        return ((TextBlock) reply.block(Duration.ofSeconds(2)).getOutput().getFirst()).getText();
    }
}
