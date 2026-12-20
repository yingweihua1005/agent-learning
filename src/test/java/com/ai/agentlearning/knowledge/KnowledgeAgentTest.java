package com.ai.agentlearning.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.agent.OwnedStateStore;
import com.ai.agentlearning.agent.delegation.ManagedSubAgentTool;
import com.ai.agentlearning.agent.sub.DomainAgentFactory;
import com.ai.agentlearning.agent.sub.order.OrderAgent;
import com.ai.agentlearning.agent.main.MainAgentConfiguration;
import com.ai.agentlearning.agent.orchestration.AgentTraceMiddleware;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.memory.MemoryRecall;
import com.ai.agentlearning.memory.MemoryRun;
import com.ai.agentlearning.token.TokenBudgetMiddleware;
import com.ai.agentlearning.token.TokenCounter;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.context.annotation.Bean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 启动主 Agent 的真实 Spring 装配和 ReAct 循环，替换模型、知识服务与持久层。 */
class KnowledgeAgentTest {
    private static class Store extends InMemoryAgentStateStore implements OwnedStateStore {
        @Override public long saveOwned(String u, String s, String key, State state, long v, SessionLock lock) {
            throw new AssertionError("本测试无需恢复或压缩");
        }
    }
    private final Store store = new Store();
    private final List<String> queries = new ArrayList<>();
    private final List<List<Msg>> inputs = new ArrayList<>();
    private final List<List<String>> tools = new ArrayList<>();
    private boolean empty;
    private boolean callTool;
    private boolean mixed;

    private ApplicationContextRunner runner() {
        var model = mock(OpenAIChatModel.class);
        when(model.getModelName()).thenReturn("test");
        when(model.stream(any(),any(),any())).thenAnswer(call -> {
            List<Msg> messages = call.getArgument(0);
            List<ToolSchema> schemas = call.getArgument(1);
            inputs.add(List.copyOf(messages));
            tools.add(schemas == null ? List.of() : schemas.stream().map(ToolSchema::getName).toList());
            if (mixed) {
                var tool = switch (inputs.size()) {
                    case 1 -> new ToolUseBlock("order", "order_agent", Map.of("message","查订单 A100"));
                    case 2 -> new ToolUseBlock("get", "get_order", Map.of("orderNo","A100"));
                    case 4 -> new ToolUseBlock("kb", "knowledge_search", Map.of("query","签收后退款条件"));
                    default -> null;
                };
                if (tool != null) return Flux.just(new ChatResponse(tool.getId(), List.of(tool), null, null, "tool_calls"));
            }
            if (callTool && inputs.size() == 1) {
                return Flux.just(new ChatResponse("call", List.of(new ToolUseBlock("search1", "knowledge_search",
                        Map.of("query","额外收费是否合规"))), null, null, "tool_calls"));
            }
            return Flux.just(new ChatResponse("reply", List.of(TextBlock.builder().text("答复").build()), null, null, "stop"));
        });
        return new ApplicationContextRunner()
                .withUserConfiguration(MainAgentConfiguration.class, AgentRuntime.class, KnowledgeRecall.class,
                        AgentTraceMiddleware.class, TokenCounter.class, TokenBudgetMiddleware.class)
                .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(OpenAIChatModel.class, () -> model)
                .withBean(OwnedStateStore.class, () -> store)
                .withBean(MemoryProperties.class, () -> new MemoryProperties("redis://localhost", Duration.ofHours(1), 20))
                .withBean(TokenBudgetProperties.class, () -> new TokenBudgetProperties(true, 4096, 3000, "cl100k_base"))
                .withBean(MemoryRecall.class, () -> mock(MemoryRecall.class))
                .withBean(Toolkit.class, () -> new Toolkit())
                .withBean(RagSearchClient.class, () -> (q,u,t) -> {
                    queries.add(q);
                    if (q.equals("签收后退款条件")) {
                        return Mono.just(List.of(new KnowledgeDocument("2","签收","规范B","签收条款ABC",0.95,"售后")));
                    }
                    return Mono.just(empty ? List.of() : List.of(new KnowledgeDocument("1","售后","规范A",
                            "知识证据XYZ",0.99,"售后")));
                })
                .withPropertyValues("agent.knowledge.enabled=true", "agent.knowledge.url=http://localhost/search",
                        "agent.knowledge.client-key=test", "agent.knowledge.client-secret=dummy");
    }

    private String ask(AgentRuntime runtime, String question) {
        var result = runtime.streamEvents("u","s",question,null,new MemoryRun("u",question,"turn",1))
                .ofType(AgentResultEvent.class).single().block(Duration.ofSeconds(8));
        return result.getResult().getTextContent();
    }

    private boolean hasEvidence(List<Msg> messages) {
        return messages.stream().anyMatch(m -> m.getTextContent().contains("知识证据XYZ"));
    }

    @Test void firstReasoningSeesEvidenceWithoutChangingHistoryOrUserQuestion() {
        runner().run(ctx -> {
            var runtime = ctx.getBean(AgentRuntime.class);
            assertEquals("答复", ask(runtime,"师傅上门怎么收费？"));
            assertEquals(List.of("师傅上门怎么收费？"), queries);
            assertTrue(hasEvidence(inputs.getFirst()));
            assertEquals("师傅上门怎么收费？", inputs.getFirst().getLast().getTextContent());
            assertEquals(MsgRole.USER, inputs.getFirst().getLast().getRole());
            assertTrue(tools.getFirst().contains("knowledge_search"));
            ask(runtime,"谢谢");
            assertFalse(hasEvidence(inputs.getLast()));
            assertFalse(tools.getLast().contains("knowledge_search"));
            assertEquals(1, queries.size());
        });
    }

    @Test void toolInvocationAddsOnlyEphemeralEvidenceToNextReasoning() {
        callTool = true;
        runner().withPropertyValues("agent.knowledge.policy.default-mode=AUTO").run(ctx -> {
            assertEquals("答复", ask(ctx.getBean(AgentRuntime.class),"师傅来了又让我多付钱"));
            assertEquals(List.of("额外收费是否合规"), queries);
            assertFalse(hasEvidence(inputs.getFirst()));
            assertTrue(hasEvidence(inputs.getLast()));
            var saved = store.get("u","s","agent_state",AgentState.class).orElseThrow();
            assertFalse(hasEvidence(saved.getContext()));
            assertTrue(saved.getContext().stream().anyMatch(m -> m.getRole() == MsgRole.TOOL));
        });
    }

    @Test void emptyPolicyBypassesModelWhileMixedTaskStillRuns() {
        empty = true;
        runner().run(ctx -> {
            var runtime = ctx.getBean(AgentRuntime.class);
            assertTrue(ask(runtime, "退款多久到账？").contains("无法确认"));
            assertTrue(inputs.isEmpty());
            assertEquals("答复", ask(runtime, "订单 A100 还能退款吗？"));
            assertTrue(inputs.getFirst().stream().anyMatch(m -> m.getTextContent().contains("EMPTY")));
        });
    }

    @Test void featureOffLeavesMainToolkitAndRequestsAlone() {
        runner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("agent.knowledge.enabled=false", "agent.knowledge.url=").run(ctx -> {
            assertEquals("答复", ask(ctx.getBean(AgentRuntime.class), "平台怎么收费？"));
            assertTrue(queries.isEmpty());
            assertFalse(tools.getFirst().contains("knowledge_search"));
        });
    }

    @Test void prefetchOnlyDoesNotExposeSearchTool() {
        runner().withPropertyValues("agent.knowledge.tool.enabled=false").run(ctx -> {
            ask(ctx.getBean(AgentRuntime.class), "退款到账时效");
            assertTrue(hasEvidence(inputs.getFirst()));
            assertFalse(tools.getFirst().contains("knowledge_search"));
        });
    }

    @Test void toolCanOperateWithoutPrefetch() {
        callTool = true;
        runner().withPropertyValues("agent.knowledge.policy.enabled=false").run(ctx -> {
            ask(ctx.getBean(AgentRuntime.class), "上门怎么收费");
            assertEquals(List.of("额外收费是否合规"), queries);
            assertFalse(hasEvidence(inputs.getFirst()));
            assertTrue(hasEvidence(inputs.getLast()));
        });
    }

    static class Orders {
        @Bean ManagedSubAgentTool order(DomainAgentFactory factory, SimpleMeterRegistry registry) {
            AgentTool endpoint = mock(AgentTool.class);
            when(endpoint.getName()).thenReturn("get_order");
            when(endpoint.getDescription()).thenReturn("查单");
            when(endpoint.getParameters()).thenReturn(Map.of("type","object","properties",
                    Map.of("orderNo", Map.of("type","string")), "required", List.of("orderNo")));
            when(endpoint.callAsync(any())).thenReturn(Mono.just(ToolResultBlock.text(
                    "{\"orderNo\":\"A100\",\"orderStatus\":\"DELIVERED\"}")));
            return new ManagedSubAgentTool(OrderAgent.DOMAIN, List.of(endpoint), factory, Duration.ofSeconds(4), registry);
        }
    }

    @Test void diagnosticsCaptureNestedCallsWithoutBusinessData() {
        mixed = true;
        runner().withUserConfiguration(Orders.class, DomainAgentFactory.class).run(ctx -> {
            var trace = new com.ai.agentlearning.observability.TurnTrace(300);
            var run = new MemoryRun("u","订单 A100 还能退款吗？","turn",1);
            run.diagnostic = trace.root;
            ctx.getBean(AgentRuntime.class).streamEvents("u","s",run.question,null,run).blockLast(Duration.ofSeconds(8));
            var s = trace.finish("u",new com.ai.agentlearning.entity.TurnExecution("s","turn",1),"SUCCEEDED",null);
            assertEquals(5,s.count("MODEL"));
            assertEquals(5,s.count("BUDGET"));
            assertEquals(2,s.count("AGENT"));
            assertEquals(1,s.count("DELEGATION"));
            assertEquals(2,s.count("RAG_SEARCH"));
            assertEquals(2,s.sum("RAG_FILTER","added"));
            assertEquals(0,s.count("MCP"),"local stub is not a remote call");
            assertFalse(s.nodes().stream().anyMatch(n->n.status().equals("CANCELLED")),s.nodes().toString());
            for (String secret : List.of("A100","知识证据XYZ","签收条款ABC","DELIVERED")) {
                assertFalse(s.nodes().toString().contains(secret));
            }
        });
    }

    @Test void mainCombinesPrefetchOrderAndFollowUpWithoutExposingKnowledgeToChild() {
        mixed = true;
        runner().withUserConfiguration(Orders.class, DomainAgentFactory.class).run(ctx -> {
            ask(ctx.getBean(AgentRuntime.class), "订单 A100 还能退款吗？");
            assertEquals(5, inputs.size());
            assertEquals(List.of("订单 还能退款吗？","签收后退款条件"), queries);
            assertEquals(List.of("get_order"), tools.get(1));
            assertFalse(hasEvidence(inputs.get(1)));
            assertTrue(hasEvidence(inputs.getLast()));
            assertTrue(inputs.getLast().stream().anyMatch(m -> m.getTextContent().contains("签收条款ABC")));
            assertTrue(inputs.getLast().stream().flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                    .flatMap(b -> b.getOutput().stream()).filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast).anyMatch(b -> b.getText().contains("DELIVERED")));
        });
    }
}
