package com.ai.agentlearning.agent.delegation;

import com.ai.agentlearning.observability.TurnTrace;
import static com.ai.agentlearning.agent.delegation.AgentStatus.*;

import com.ai.agentlearning.agent.orchestration.AgentCallBudget;
import com.ai.agentlearning.agent.sub.Domain;
import com.ai.agentlearning.agent.sub.DomainAgentFactory;
import com.ai.agentlearning.memory.MemoryRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * ManagedSubAgentTool 负责将子 Agent 封装成工具，管理任务委派
 * Agent as Tool 的边界。SDK 原生 SubAgentTool 允许模型传 session_id，也会把子助手回答原样返回。
 * 此处复用 AgentTool 和框架的 ToolExecutor，但由服务端分配子会话，按结构化协议回传查询事实。
 * 本工具是共享的。下面所有跟某次任务有关的对象都在订阅后创建，不在单例上保存用户数据。
 */
@Slf4j
public final class ManagedSubAgentTool implements AgentTool {
    private final Domain domain;
    private final List<AgentTool> tools;
    private final DomainAgentFactory factory;
    private final Duration timeout;
    private final MeterRegistry metrics;

    public ManagedSubAgentTool(Domain domain, List<AgentTool> tools, DomainAgentFactory factory,
                               Duration timeout, MeterRegistry metrics) {
        this.domain = domain;
        this.tools = List.copyOf(tools);
        this.factory = factory;
        this.timeout = timeout;
        this.metrics = metrics;
    }

    @Override public String getName() { return domain.name(); }
    @Override public String getDescription() { return domain.description(); }
    @Override public boolean isReadOnly() { return true; }
    @Override public boolean isTimeoutManaged() { return true; }

    @Override public Map<String, Object> getParameters() {
        return Map.of("type", "object", "required", List.of("message"), "additionalProperties", false,
                "properties", Map.of("message", Map.of("type", "string",
                        "description", "单个只读查询目标及必要参数，不附带整段历史或账号信息")));
    }

    @Override public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
        return Mono.defer(() -> {
            var parent = call.getRuntimeContext();
            //taskId 是主 Agent 每次向子 Agent 委派任务时生成的唯一任务编号，主要用于子任务的上下文隔离和调用链路追踪。每次执行委派都会生成一个新的 taskId，即使调用的是同一个子 Agent。
            String taskId = UUID.randomUUID().toString();
            var node = TurnTrace.from(parent).child("DELEGATION",getName()).attr("taskId",taskId)
                    .attr("timeoutMs",timeout.toMillis());
            AgentCallBudget budget = parent == null ? null : parent.get(AgentCallBudget.KEY);
            MemoryRun run = parent == null ? null : parent.get(MemoryRun.KEY);
            if (budget == null || run == null || run.turn == null || parent.getAgentState() == null
                    || !run.user.equals(parent.getUserId())) {
                return rejected(node,taskId, DENIED, "NO_TRUSTED_CONTEXT");
            }
            run.usedTool = true;
            if (call.getInput().size() != 1 || !(call.getInput().get("message") instanceof String text)
                    || text.isBlank() || text.length() > 2000) {
                return rejected(node,taskId, FAILED, "INVALID_ARGUMENTS");
            }
            var task = new AgentRequest(taskId, run.user, parent.getSessionId(), run.turn, getName(),
                    text.strip(), Instant.now().plus(timeout));
            var evidence = QueryEvidence.from(parent.getAgentState().getContext());
            var gate = node.child("TASK_BUDGET","委派预算");
            String denied = budget.acquire(getName(),task.message(),gate);
            gate.attr("reason",denied).end(denied == null ? "SUCCESS" : "REJECTED");
            if (denied != null) return rejected(node,taskId, FAILED, denied);

            long start = System.nanoTime();
            String callId = call.getToolUseBlock() == null ? null : call.getToolUseBlock().getId();
            if (callId != null && !callId.matches("[a-zA-Z0-9_-]{1,128}")) callId = "invalid";
            log.info("开始委派 turnId={} taskId={} agent={} toolCallId={}", task.turnId(), taskId, getName(), callId);
            // using 的 eager 清理在下游拿到结果前释放名额，错误、取消时同样归还，避免串行下一步误判并发超限。
            return Mono.using(() -> budget, limit -> Mono.defer(() -> invoke(task, limit, evidence, node))
                            .timeout(Duration.between(Instant.now(), task.deadline()), Mono.just(DomainResult.error(TIMEOUT, "TASK_TIMEOUT")))
                            .onErrorResume(e -> {
                                log.warn("子任务异常 turnId={} taskId={} agent={} type={}",
                                        task.turnId(), taskId, getName(), e.getClass().getSimpleName());
                                return Mono.just(DomainResult.error(FAILED, "CHILD_ERROR"));
                            })
                            .map(result -> {
                                node.attr("reason",result.errorCode()).end(result.status().name());
                                long elapsed = System.nanoTime() - start;
                                metrics.timer("agent.delegation.duration", "agent", getName(),
                                        "status", result.status().name()).record(elapsed, TimeUnit.NANOSECONDS);
                                log.info("委派完成 turnId={} taskId={} agent={} status={} elapsedMs={}",
                                        task.turnId(), taskId, getName(), result.status(), elapsed / 1_000_000);
                                String hint = result.status() == NEED_INPUT ? domain.followUp() : null;
                                return new AgentResponse(taskId, getName(), result.status(), hint,
                                        result.data(), result.errorCode()).asToolResult();
                            }), AgentCallBudget::release).doOnError(node::error).doOnCancel(() -> node.end("CANCELLED"));
        });
    }

    private Mono<ToolResultBlock> rejected(TurnTrace.Node node,String taskId, AgentStatus status, String code) {
        node.attr("reason",code).end("REJECTED");
        return Mono.just(new AgentResponse(taskId, getName(), status, null, null, code).asToolResult());
    }

    private Mono<DomainResult> invoke(AgentRequest task, AgentCallBudget budget, QueryEvidence evidence, TurnTrace.Node node) {
        if (tools.isEmpty()) return Mono.just(DomainResult.error(UNAVAILABLE, "NO_DOMAIN_TOOLS"));
        // 主助手的两次委派可并发，各分支使用各自服务提供的查询工具。身份签名仍走已有 IdentityGuardedTool。
        var result = new AtomicReference<DomainResult>();
        var toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        tools.forEach(tool -> toolkit.registerAgentTool(new DelegatedQuery(tool, domain, evidence, result)));

        // 不复制父上下文。只传认证身份、追踪号和共享预算，既不注入主记忆，也不共享 Redis 历史。
        var branch = node.child("AGENT",getName()).attr("taskId",task.taskId());
        var childContext = RuntimeContext.builder().userId(task.userId()).sessionId(task.taskId())
                .put("turnId", task.turnId()).put("taskId", task.taskId()).put(AgentCallBudget.KEY, budget).build();

      // 真正创建子 Agent 实例
        childContext.put(TurnTrace.Node.class,branch);
        var child = factory.create(domain, toolkit);

        // 用 call 消费子 Agent 的完整推理循环，内部增量不进入网页。只有主 Agent 的事件流连接 SSE。
        // 没有实际查询时不得把模型的自由文本当成业务结果，退回领域追问。
        return child.call(task.message(), childContext)
                .map(answer -> result.get() == null ? DomainResult.error(NEED_INPUT, "CLARIFY") : result.get())
                .switchIfEmpty(Mono.just(DomainResult.error(FAILED, "EMPTY_CHILD_RESULT")))
                .doOnNext(outcome -> branch.end(outcome.status().name()))
                .doOnError(branch::error)
                .doOnCancel(() -> {
                    branch.end("CANCELLED");
                    child.interrupt(childContext);
                });
    }
}
