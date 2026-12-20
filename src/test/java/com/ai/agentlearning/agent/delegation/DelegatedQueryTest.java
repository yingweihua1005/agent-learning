package com.ai.agentlearning.agent.delegation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ai.agentlearning.agent.sub.order.OrderAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

class DelegatedQueryTest {
    private final AgentTool signed = mock(AgentTool.class);
    private final AtomicReference<DomainResult> result = new AtomicReference<>();
    private final QueryEvidence evidence = QueryEvidence.from(List.of(
            Msg.builder().role(MsgRole.USER).textContent("查订单 A100").build()));

    private void invoke(Map<String, Object> input) {
        var query = new DelegatedQuery(signed, OrderAgent.DOMAIN, evidence, result);
        var context = RuntimeContext.builder().userId("user").sessionId("child").build();
        query.callAsync(ToolCallParam.builder().runtimeContext(context).input(input).build()).block();
    }

    @Test void extraDeclaredFiltersSurviveDelegationAndOnlyOneQueryRuns() {
        when(signed.getParameters()).thenReturn(Map.of("properties",
                Map.of("filter", Map.of(), "page", Map.of()), "required", List.of("filter")));
        when(signed.callAsync(any())).thenReturn(Mono.just(ToolResultBlock.text("[]")));
        var args = Map.<String, Object>of("filter", Map.of("status", "PAID"), "page", 2);
        invoke(args);
        invoke(args);
        var captured = ArgumentCaptor.forClass(ToolCallParam.class);
        verify(signed).callAsync(captured.capture());
        assertEquals(args, captured.getValue().getInput());
        assertEquals(AgentStatus.NOT_FOUND, result.get().status());
    }

    @Test void missingRequiredAndUnlistedArgumentsNeverReachMcp() {
        when(signed.getParameters()).thenReturn(Map.of("properties", Map.of("page", Map.of()),
                "required", List.of("page")));
        invoke(Map.of());
        invoke(Map.of("page", 2, "callerToken", "fake"));
        invoke(Map.of("page", 2, "traceId", "fake"));
        verify(signed, never()).callAsync(any());
    }

    @Test void renamedIdentifierStillRequiresEvidenceBeforeCallingMcp() {
        when(signed.getParameters()).thenReturn(Map.of("properties", Map.of("ref", Map.of())));
        invoke(Map.of("ref", "B200"));
        assertEquals(AgentStatus.NEED_INPUT, result.get().status());
        assertEquals("UNVERIFIED_ID", result.get().errorCode());
        verify(signed, never()).callAsync(any());
    }
}
