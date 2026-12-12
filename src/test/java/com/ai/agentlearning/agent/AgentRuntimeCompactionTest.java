package com.ai.agentlearning.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.token.TokenCounter;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import com.ai.agentlearning.concurrency.SessionLock;
import io.agentscope.core.state.VersionedState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link AgentRuntime#compactHistory} 的单元测试：验证按 token 裁剪的正确性——
 * 这是 token 预算"主动防御"那一层，确保正常路径上历史不超限、且裁剪落在问答边界。
 * 依赖（Redis 存储、Agent 缓存）用 Mockito 隔离，token 计数用真实计量器，保证口径真实。
 */
class AgentRuntimeCompactionTest {

    /** 被测运行时，依赖用反射注入 mock。 */
    private AgentRuntime runtime;

    /** mock 状态存储：返回构造的历史，并捕获裁剪后写回的状态。 */
    private OwnedStateStore store;
    private final SessionLock lock = mock(SessionLock.class);

    /** 真实计量器，用于断言裁剪结果落入预算。 */
    private TokenCounter counter;

    /** 真实指标注册表，用于断言裁剪的成功与放弃都被计数。 */
    private SimpleMeterRegistry registry;

    /** 测试用的用户与会话标识。 */
    private static final String USER = "u-1";

    /** 测试用的会话标识。 */
    private static final String SESSION = "s-1";

    /** 每个测试前构造被测对象并注入 mock 依赖。 */
    @BeforeEach
    void setUp() throws Exception {
        runtime = new AgentRuntime();
        store = mock(OwnedStateStore.class);
        counter = new TokenCounter();
        Field counterProps = TokenCounter.class.getDeclaredField("properties");
        counterProps.setAccessible(true);
        counterProps.set(counter, new TokenBudgetProperties(true, 32000, 24000, "cl100k_base"));
        counter.init();

        registry = new SimpleMeterRegistry();
        setField("agentStateStore", store);
        setField("agent", mock(ReActAgent.class));
        setField("memoryProperties", new MemoryProperties("redis://localhost:6379", Duration.ofHours(48), 20));
        setField("tokenBudgetProperties", new TokenBudgetProperties(true, 32000, 24000, "cl100k_base"));
        setField("tokenCounter", counter);
        setField("meterRegistry", registry);
        // Counter 在 @PostConstruct 里注册，必须显式调用（单测不走 Spring 容器）。
        runtime.init();

        // saveOwned 默认返回成功版本号（UNVERSIONED = -1 表示失败）。
        when(store.saveOwned(anyString(), anyString(), anyString(), any(), anyLong(), any())).thenReturn(1L);
    }

    /** 读取某个 result 标签下的裁剪计数。 */
    private double count(String result) {
        return registry.get("agent.memory.compaction").tag("result", result).counter().count();
    }

    /** 用反射把 mock 注入 AgentRuntime 的私有 @Resource 字段。 */
    private void setField(String name, Object value) throws Exception {
        Field field = AgentRuntime.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(runtime, value);
    }

    /** 让 mock 存储返回给定的 AgentState。 */
    private void stubState(List<Msg> context) {
        AgentState state = AgentState.builder().userId(USER).sessionId(SESSION).context(context).build();
        when(store.getVersioned(anyString(), anyString(), anyString(), any()))
                .thenReturn(new VersionedState<>(state, 0L));
    }

    /** 历史 token 在预算内时，不应触发任何裁剪写回。 */
    @Test
    @DisplayName("预算内不裁剪")
    void keepsHistoryWithinBudget() {
        List<Msg> context = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            context.add(msg(MsgRole.USER, "问题" + i));
            context.add(msg(MsgRole.ASSISTANT, "回答" + i));
        }
        stubState(context);

        runtime.compactHistory(USER, SESSION, lock);

        verify(store, never()).saveOwned(anyString(), anyString(), anyString(), any(), anyLong(), any());
        assertEquals(0.0, count("trimmed"), "预算内不应计入裁剪");
    }

    /** 历史 token 远超预算时，裁剪后应显著变短、落在问答边界、且进入历史预算。 */
    @Test
    @DisplayName("超预算按问答边界裁剪")
    void trimsOnQuestionBoundaryWhenOverBudget() {
        String huge = "这是一段很长的对话内容用于撑大token占用".repeat(150);
        List<Msg> context = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            context.add(msg(MsgRole.USER, "问题" + i + huge));
            context.add(msg(MsgRole.ASSISTANT, "回答" + i + huge));
        }
        stubState(context);

        runtime.compactHistory(USER, SESSION, lock);

        ArgumentCaptor<AgentState> captor = ArgumentCaptor.forClass(AgentState.class);
        verify(store).saveOwned(anyString(), anyString(), anyString(), captor.capture(), anyLong(), any());
        List<Msg> saved = captor.getValue().contextMutable();
        assertTrue(saved.size() < context.size(), "裁剪后消息数应减少");
        assertTrue(saved.size() > 0, "不应裁成空上下文");
        assertEquals(MsgRole.USER, saved.get(0).getRole(), "裁剪后第一条必须是 USER，落在问答边界");
        assertTrue(counter.countMessages(saved) <= 24000, "裁剪后 token 应落入历史预算");
        assertEquals(1.0, count("trimmed"), "成功裁剪应计数");
    }

    /** 最近一轮超预算时允许移除所有历史。 */
    @Test
    @DisplayName("最近一轮超预算时清空完整历史")
    void clearsHistoryWhenLatestTurnExceedsBudget() {
        String huge = "这是一段很长的对话内容用于撑大token占用".repeat(2000);
        List<Msg> context = new ArrayList<>();
        context.add(msg(MsgRole.USER, huge));
        context.add(msg(MsgRole.ASSISTANT, "短回答"));
        stubState(context);

        runtime.compactHistory(USER, SESSION, lock);

        ArgumentCaptor<AgentState> captor = ArgumentCaptor.forClass(AgentState.class);
        verify(store).saveOwned(anyString(), anyString(), anyString(), captor.capture(), anyLong(), any());
        assertTrue(captor.getValue().contextMutable().isEmpty());
        assertEquals(1.0, count("trimmed"));
    }

    /**
     * 上下文里没有任何 USER 消息（状态畸形）时，裁剪找不到问答边界，必须放弃并单独计数。
     *
     * <p>与「token 预算不可满足」是两种完全不同的放弃原因：后者属预期、可通过调配置解决，
     * 前者说明状态本身有问题，需要告警排查，因此指标必须分开。
     */
    @Test
    @DisplayName("缺少 USER 边界时放弃裁剪并单独计数")
    void skipsTrimWhenNoUserBoundary() throws Exception {
        // 把消息数上限调到 2，让 4 条 ASSISTANT 消息触发条数约束（token 远未超预算）。
        setField("memoryProperties", new MemoryProperties("redis://localhost:6379", Duration.ofHours(48), 2));
        List<Msg> context = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            context.add(msg(MsgRole.ASSISTANT, "只有回答" + i));
        }
        stubState(context);

        runtime.compactHistory(USER, SESSION, lock);

        verify(store, never()).saveOwned(anyString(), anyString(), anyString(), any(), anyLong(), any());
        assertEquals(1.0, count("skipped_no_user_boundary"), "应计入缺少 USER 裁剪边界");
        assertEquals(0.0, count("skipped_token_unsatisfiable"), "token 未超预算，不应记为预算不可满足");
    }

    /** 构造消息的小工具。 */
    private Msg msg(MsgRole role, String text) {
        return Msg.builder().role(role).textContent(text).build();
    }
}
