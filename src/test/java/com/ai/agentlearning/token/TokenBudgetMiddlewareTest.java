package com.ai.agentlearning.token;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.exception.TokenBudgetExceededException;
import com.ai.agentlearning.memory.MemoryRun;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/**
 * {@link TokenBudgetMiddleware} 单元测试：核心验证 fail-closed 语义——超限时绝不调用 next，
 * 也不把超限输入发给模型；未超限时必须原样透传。这是 token 预算能否真正生效的关键。
 */
@SuppressWarnings("unchecked")
class TokenBudgetMiddlewareTest {

    /** 被测中间件，依赖用 Mockito 注入。 */
    private TokenBudgetMiddleware middleware;

    /** mock 计量器，控制计数返回值以构造超限/未超限场景。 */
    private TokenCounter counter;

    /** mock 配置，控制上限与开关。 */
    private TokenBudgetProperties properties;

    /** mock 调用链下一个处理器，用 verify 确认是否被调用。 */
    private Function<ReasoningInput, Flux<AgentEvent>> next;

    /** 真实指标注册表，用于断言准入结果计数。 */
    private SimpleMeterRegistry registry;

    /** 每个测试前重建 mock 并注入被测对象。 */
    @BeforeEach
    void setUp() throws Exception {
        middleware = new TokenBudgetMiddleware();
        counter = mock(TokenCounter.class);
        properties = mock(TokenBudgetProperties.class);
        next = mock(Function.class);
        registry = new SimpleMeterRegistry();
        setField("tokenCounter", counter);
        setField("properties", properties);
        setField("meterRegistry", registry);
        middleware.init();

        when(properties.enabled()).thenReturn(true);
        when(properties.maxInputTokens()).thenReturn(100);
        when(counter.countMessages(any())).thenReturn(50);
        when(counter.countTools(any())).thenReturn(0);
        when(next.apply(any())).thenReturn(Flux.empty());
    }

    /** 用反射把 mock 注入中间件的私有 @Resource 字段。 */
    private void setField(String name, Object value) throws Exception {
        var field = TokenBudgetMiddleware.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(middleware, value);
    }

    /** 未超限时必须调用 next，且不产生错误。 */
    @Test
    @DisplayName("未超限透传给 next")
    void passesThroughWhenWithinBudget() {
        ReasoningInput input = new ReasoningInput(List.of(), List.of(), null);
        Flux<AgentEvent> result = middleware.onReasoning(mock(Agent.class),
                mock(RuntimeContext.class), input, next);

        StepVerifier.create(result).verifyComplete();
        verify(next).apply(input);
    }

    /** 超限时返回错误流（TokenBudgetExceededException），且绝不调用 next。 */
    @Test
    @DisplayName("超限时 fail-closed 不调用 next")
    void rejectsAndSkipsNextWhenOverBudget() {
        when(counter.countMessages(any())).thenReturn(150);
        ReasoningInput input = new ReasoningInput(List.of(), List.of(), null);

        Flux<AgentEvent> result = middleware.onReasoning(mock(Agent.class),
                mock(RuntimeContext.class), input, next);

        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertThrows(TokenBudgetExceededException.class, () -> {
                        throw error;
                    });
                    TokenBudgetExceededException ex = (TokenBudgetExceededException) error;
                    assertEquals(150, ex.actualTokens());
                    assertEquals(100, ex.limitTokens());
                })
                .verify();
        verify(next, never()).apply(any());
        assertEquals(1.0, registry.get("agent.token.admission").tag("result", "rejected").counter().count());
    }

    @Test
    void oversizedHistoryDoesNotBlockAnOtherwiseValidQuestion() {
        Msg system = Msg.builder().role(MsgRole.SYSTEM).textContent("系统提示").build();
        Msg oldQuestion = Msg.builder().role(MsgRole.USER).textContent("以前的问题").build();
        Msg oldAnswer = Msg.builder().role(MsgRole.ASSISTANT).textContent("很长的旧回答").build();
        Msg question = Msg.builder().role(MsgRole.USER).textContent("继续").build();
        var original = new ReasoningInput(List.of(system, oldQuestion, oldAnswer, question), List.of(), null);
        when(properties.maxHistoryTokens()).thenReturn(80);
        when(counter.countMessages(original.messages())).thenReturn(250);
        when(counter.countMessages(List.of(system, question))).thenReturn(25);
        when(counter.countMessages(List.of(oldQuestion, oldAnswer))).thenReturn(225);

        StepVerifier.create(middleware.onReasoning(mock(Agent.class), RuntimeContext.empty(), original, next))
                .verifyComplete();

        verify(next).apply(new ReasoningInput(List.of(system, question), List.of(), null));
        assertEquals(4, original.messages().size());
        assertEquals(1.0, registry.get("agent.token.admission").tag("result", "history_trimmed").counter().count());
    }

    @Test
    void realAgentScopeReceivesSummaryWithoutWritingItAsAnotherTurn() {
        when(properties.enabled()).thenReturn(false);
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("test-model");
        when(model.stream(any(), any(), any())).thenAnswer(call -> {
            List<Msg> messages = call.getArgument(0);
            assertEquals(List.of(MsgRole.SYSTEM, MsgRole.ASSISTANT, MsgRole.USER),
                    messages.stream().map(Msg::getRole).toList());
            assertTrue(messages.get(1).getTextContent().contains("项目青竹"));
            assertEquals("项目叫什么？", messages.getLast().getTextContent());
            return Flux.just(new ChatResponse("response",
                    List.of(TextBlock.builder().text("青竹").build()), null, null, "stop"));
        });
        var store = new InMemoryAgentStateStore();
        var agent = ReActAgent.builder().name("test").sysPrompt("简明作答")
                .model(model).stateStore(store).middleware(middleware).build();
        var context = RuntimeContext.builder().userId("u").sessionId("s")
                .put(TokenBudgetMiddleware.CONVERSATION_SUMMARY, "项目青竹").build();

        agent.streamEvents("项目叫什么？", context).blockLast(Duration.ofSeconds(5));

        AgentState saved = store.get("u", "s", "agent_state", AgentState.class).orElseThrow();
        assertEquals(List.of("项目叫什么？", "青竹"),
                saved.getContext().stream().map(Msg::getTextContent).toList());
    }

    /** 记忆不可用时只移除 memory_save，保留 MCP 等其它工具（避免降级时误清全部工具）。 */
    @Test
    @DisplayName("记忆不可用仅移除写记忆工具")
    void memoryUnavailableKeepsOtherTools() {
        var saveTool = ToolSchema.builder().name("memory_save").description("save").build();
        var mcpTool = ToolSchema.builder().name("first__get_order").description("order").build();
        var input = new ReasoningInput(List.of(), List.of(saveTool, mcpTool), null);
        var context = RuntimeContext.builder().put(MemoryRun.KEY, new MemoryRun("u","q","turn",1)).build();
        StepVerifier.create(middleware.onReasoning(mock(Agent.class), context, input, next)).verifyComplete();
        var actual = ArgumentCaptor.forClass(ReasoningInput.class);
        verify(next).apply(actual.capture());
        assertEquals(List.of("first__get_order"), actual.getValue().tools().stream().map(ToolSchema::getName).toList());
        assertEquals(2, input.tools().size());
    }

    /** 预算关闭时完全透传，即使"计数超限"也不拦截——用于灰度对照。 */
    @Test
    @DisplayName("关闭预算时透传")
    void passesThroughWhenDisabled() throws Exception {
        when(properties.enabled()).thenReturn(false);
        when(counter.countMessages(any())).thenReturn(9999);
        ReasoningInput input = new ReasoningInput(List.of(), List.of(), null);

        Flux<AgentEvent> result = middleware.onReasoning(mock(Agent.class),
                mock(RuntimeContext.class), input, next);

        StepVerifier.create(result).verifyComplete();
        verify(next).apply(input);
    }
}
