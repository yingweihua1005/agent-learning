package com.ai.agentlearning.concurrency;

import io.agentscope.core.ReActAgent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

/**
 * 把 AgentScope 内部的乐观锁冲突计数暴露成 Micrometer 指标。
 *
 * <p>框架把冲突次数累加在 {@code ReActAgent.stateConflictCount}（{@code AtomicLong}）里，
 * 只提供 {@code getStateConflictCount()} 读接口，没有任何导出途径。本类用
 * {@link Gauge} 定期读取该值——用 Gauge 而不是 Counter，是因为计数器的所有权在框架手里，
 * 我们只能读不能加，用 Counter 会在注册时固定初值，之后就与真实值脱节。
 *
 * <p><b>怎么读这个指标</b>：会话锁生效后，冲突应当是极罕见的异常事件。
 * {@code agent_state_conflicts} 持续增长说明锁租约太短、Redis 抖动频繁，或者存在绕过锁的
 * 写入路径（例如有人在别处直接调 {@code agentStateStore.save}）。
 */
@Component
public class StateConflictMetrics {

    /** AgentScope ReActAgent 单例；冲突计数由框架维护。 */
    @Resource
    private ReActAgent agent;
    /** 指标注册表；Gauge 注册需要它。 */
    @Resource
    private MeterRegistry meterRegistry;

    /**
     * 依赖注入完成后注册冲突计数 Gauge。
     *
     * <p>注册动作依赖 {@code agent} 与 {@code meterRegistry} 都已就位，因此放在
     * {@code @PostConstruct} 而不是字段声明处——字段注入的赋值发生在本方法之前。
     */
    @PostConstruct
    public void registerGauge() {
        // Gauge 每次被采集时回调，这里读的是框架当前值，不需要自己维护状态。
        Gauge.builder("agent.state.conflicts", agent, ReActAgent::getStateConflictCount)
                .description("AgentScope 乐观锁 CAS 冲突累计次数；会话锁生效后应接近零")
                .register(meterRegistry);
    }

    /** 返回框架当前累计的冲突次数，供健康检查与日志使用。 */
    public long conflictCount() {
        return agent.getStateConflictCount();
    }
}
