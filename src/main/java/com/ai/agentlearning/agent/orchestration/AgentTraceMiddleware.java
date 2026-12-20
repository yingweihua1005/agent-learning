package com.ai.agentlearning.agent.orchestration;

import com.ai.agentlearning.observability.TurnTrace;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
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
        return Flux.deferContextual(view -> {
            long start = System.nanoTime();
            var node = view.getOrDefault(TurnTrace.Node.class, TurnTrace.from(context))
                    .child("MODEL","模型调用");
            if (node != TurnTrace.OFF) node.attr("agent",agent.getName()).attr("model",input.model().getModelName());
            var first = new java.util.concurrent.atomic.AtomicBoolean();
            return Flux.defer(() -> next.apply(input)).doOnNext(event -> {
                if (node == TurnTrace.OFF) return;
                if (event instanceof ModelCallEndEvent end) {
                    node.usage(end.getUsage());
                    node.end("SUCCESS");
                } else if (event instanceof ToolCallStartEvent tool) {
                    String name = tool.getToolCallName();
                    if (input.tools().stream().anyMatch(t -> t.getName().equals(name))) {
                        node.child("TOOL_CHOICE",name).end("SUCCESS");
                    }
                } else if (event instanceof TextBlockDeltaEvent delta && delta.getDelta() != null
                        && !delta.getDelta().isBlank() && first.compareAndSet(false,true)) {
                    node.attr("firstTextMs",(System.nanoTime()-start)/1_000_000);
                }
            }).doOnError(node::error).doFinally(signal -> {
                node.terminal(signal);
                metrics.counter("agent.manager.model.calls", "agent", agent.getName(), "signal", signal.name()).increment();
                log.info("模型调用 turnId={} taskId={} agent={} signal={} elapsedMs={}",
                        context.get("turnId"), context.get("taskId"), agent.getName(), signal,
                        (System.nanoTime() - start) / 1_000_000);
            });
        });
    }
}
