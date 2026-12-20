package com.ai.agentlearning.observability;

import com.ai.agentlearning.entity.TurnExecution;
import io.agentscope.core.model.ChatUsage;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

class TurnTraceTest {
    private final AtomicLong clock = new AtomicLong();
    private final TurnTrace trace = new TurnTrace(clock::get, 300);
    private final TurnExecution key = new TurnExecution("session","turn",2);

    @Test void overlappingBranchesHaveSeparateParentsAndDoNotDoubleCountWallTime() {
        var order = trace.root.child("DELEGATION","order_agent");
        var ticket = trace.root.child("DELEGATION","ticket_agent");
        var a = order.child("MODEL","首次推理");
        clock.set(2);
        var b = ticket.child("MODEL","首次推理");
        clock.set(4);
        a.usage(new ChatUsage(20,5,0d));
        a.end("SUCCESS");
        order.end("COMPLETED");
        clock.set(7);
        b.end("TIMEOUT");
        ticket.end("TIMEOUT");
        var s = trace.finish("u",key,"SUCCEEDED",null);
        assertEquals(7, s.wall("MODEL"));
        assertEquals(9, s.sum("MODEL","elapsedMs"));
        assertEquals(20, s.sum("MODEL","inputTokens"));
        assertEquals(1, s.usageCount());
        assertEquals("PARTIAL", s.answerType());
        assertEquals(List.of(2,3), s.nodes().stream().filter(n->n.type().equals("MODEL")).map(TurnTrace.Entry::parentId).toList());
        assertNull(trace.finish("u",key,"INTERRUPTED",null));
    }

    @Test void cappedSnapshotDoesNotRetainLateWrites() {
        IntStream.range(0,500).parallel().forEach(i -> trace.root.child("MODEL","模型").end("SUCCESS"));
        var s = trace.finish("u",key,"FAILED","TIMEOUT");
        assertEquals(300,s.nodes().size());
        assertEquals(300,s.nodes().stream().map(TurnTrace.Entry::id).distinct().count());
        assertEquals("PARTIAL",s.completeness());
        assertNull(s.firstTextMs());
    }

    @Test void missingProviderUsageIsNotReportedAsZeroConsumption() {
        var model = trace.root.child("MODEL","模型调用");
        model.usage(new ChatUsage(0,0,0d));
        model.end("SUCCESS");
        var s = trace.finish("u",key,"SUCCEEDED",null);
        assertEquals(0,s.usageCount());
        assertEquals("PARTIAL",s.completeness());
    }

    @Test void notFoundIsAnAuthoritativeOutcomeAndNotAServiceFailure() {
        trace.root.child("DELEGATION","order_agent").end("NOT_FOUND");
        var s = trace.finish("u",key,"SUCCEEDED",null);
        assertEquals("NOT_FOUND",s.answerType());
    }

    @Test void noModelFallbackIsDistinctFromSuccessfulGeneration() {
        trace.root.child("RAG_FALLBACK","直接降级").end("DEGRADED");
        var s = trace.finish("u", key, "SUCCEEDED",null);
        assertEquals("FALLBACK",s.answerType());
        assertEquals(0,s.count("MODEL"));
    }
}
