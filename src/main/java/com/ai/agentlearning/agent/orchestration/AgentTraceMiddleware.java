package com.ai.agentlearning.agent.orchestration;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 主子 Agent 共用的模型边界。日志只记录关联 ID 与耗时，指标仅用固定角色和结束信号作为标签。 */
@Slf4j
@Component
public final class AgentTraceMiddleware implements MiddlewareBase {
    private final MeterRegistry metrics;

    public AgentTraceMiddleware(MeterRegistry metrics) {
        this.metrics = metrics;
    }

    @Override public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext context, ModelCallInput input,
                                                 Function<ModelCallInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            long start = System.nanoTime();
            return next.apply(input).doFinally(signal -> {
                metrics.counter("agent.manager.model.calls", "agent", agent.getName(), "signal", signal.name()).increment();
                log.info("模型调用 turnId={} taskId={} agent={} signal={} elapsedMs={}",
                        context.get("turnId"), context.get("taskId"), agent.getName(), signal,
                        (System.nanoTime() - start) / 1_000_000);
            });
        });
    }
}
