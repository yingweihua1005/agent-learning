package com.ai.agentlearning.agent.delegation;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.util.List;
import org.junit.jupiter.api.Test;

class QueryEvidenceTest {
    @Test void onlyWholeUserIdentifiersAndVerifiedFieldsMayStartDownstreamQueries() {
        var user = Msg.builder().role(MsgRole.USER).textContent("查这单A100-X 还有 b234").build();
        var generated = Msg.builder().role(MsgRole.ASSISTANT).textContent("查订单 C400").build();
        var data = new ObjectMapper().createObjectNode().put("orderNo","ORD-123456")
                .put("title","查 D500").put("ticketNo","TKT-6789");
        var tool = new AgentResponse("t", "ticket_agent", AgentStatus.COMPLETED, null, data, null)
                .asToolResult().withIdAndName("call-1", "ticket_agent");
        var message = Msg.builder().role(MsgRole.TOOL).content(tool).build();
        var evidence = QueryEvidence.from(List.of(user, generated, message));
        assertFalse(evidence.allows("orderNo", "A100"));
        assertTrue(evidence.allows("orderNo", "B234"));
        assertFalse(evidence.allows("orderNo", "C400"));
        assertFalse(evidence.allows("orderNo", "D500"));
        assertFalse(evidence.allows("orderNo", "TKT-6789"));
        assertTrue(evidence.allows("orderNo", "ORD-123456"));
    }
}
