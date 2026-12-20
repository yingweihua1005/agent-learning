package com.ai.agentlearning.agent.delegation;

import com.ai.agentlearning.observability.TurnTrace;
import static com.ai.agentlearning.agent.delegation.AgentStatus.*;

import com.ai.agentlearning.agent.sub.Domain;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * 每个子任务私有的 MCP 边界。先经过原有身份包装与签名，再把结果裁剪成领域允许的字段。
 * 子模型和主模型看到同一份已核验数据。不能直接解析子模型最后一句话来决定订单状态。
 */
@Slf4j
final class DelegatedQuery implements AgentTool {
    private final AgentTool signed;
    private final Domain domain;
    private final QueryEvidence evidence;
    private final AtomicReference<DomainResult> result;

    DelegatedQuery(AgentTool signed, Domain domain, QueryEvidence evidence,
                   AtomicReference<DomainResult> result) {
        this.evidence = evidence;
        this.signed = signed;
        this.domain = domain;
        this.result = result;
    }

    @Override public String getName() { return signed.getName(); }
    @Override public String getDescription() { return signed.getDescription(); }
    @Override public Map<String, Object> getParameters() { return signed.getParameters(); }
    @Override public boolean isReadOnly() { return true; }

    @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.defer(() -> {
            var node = TurnTrace.from(param.getRuntimeContext()).child("TOOL",getName());
            var gate = node.child("VALIDATION","参数与编号来源核验");
            // 一个委派代表一个查询目标。多个独立目标由 Manager 分开委派，避免后一个结果覆盖前一个。
            // 子 Toolkit 显式串行，先完成的有效操作只读一次，即使模型重复请求也不会重放 MCP。
            if (result.get() != null) {
                gate.attr("reason","ALREADY_QUERIED").end("REJECTED");
                node.end("REJECTED");
                return Mono.just(ToolResultBlock.error("该任务已有结果，请结束本次查询"));
            }
            // 透传已声明的业务入参，避免把分页、筛选等参数丢掉。身份和追踪字段由签名层管理，
            // 不在模型可见 Schema 里。未知字段直接拒绝，不能静默忽略筛选条件后扩大查询范围。
            Map<String, Object> args = param.getInput() == null ? Map.of() : param.getInput();
            var schema = signed.getParameters();
            var fields = schema.get("properties") instanceof Map<?, ?> properties ? properties : Map.of();
            if (!fields.keySet().containsAll(args.keySet())
                    || (schema.get("required") instanceof List<?> required
                    && required.stream().anyMatch(key -> args.get(key) == null))) {
                gate.attr("reason","INVALID_ARGUMENTS").end("REJECTED");
                node.end("REJECTED");
                return Mono.just(ToolResultBlock.error("请按工具参数定义补充或修正查询条件"));
            }

            // 当前订单、工单详情都接收业务编号。逐项核对非枚举文本的来源，不依赖工具名或参数名。
            // Schema 中明确列出的枚举值可由模型选择。分页等非文本条件保留原始类型。
            var verified = new HashSet<String>();
            for (var entry : args.entrySet()) {
                if (!(entry.getValue() instanceof String text)) continue;
                if (fields.get(entry.getKey()) instanceof Map<?, ?> field
                        && field.get("enum") instanceof List<?> options && options.contains(text)) continue;
                if (text.isBlank() || text.length() > 80 || !evidence.allows(domain.idField(), text)) {
                    gate.attr("reason","UNVERIFIED_ID").end("REJECTED");
                    node.end("NEED_INPUT");
                    result.set(DomainResult.error(NEED_INPUT, "UNVERIFIED_ID"));
                    return Mono.just(ToolResultBlock.text("NEED_INPUT"));
                }
                verified.add(text);
            }
            gate.attr("verified",verified.size()).end("SUCCESS");
            var context = param.getRuntimeContext();
            log.info("工具调用 turnId={} taskId={} tool={}", context.get("turnId"), context.get("taskId"), getName());
            return signed.callAsync(ToolCallParam.builder(param).input(args).build())
                    .contextWrite(c -> c.put(TurnTrace.Node.class,node))
                    .map(block -> DomainResult.read(domain, verified, block))
                    .switchIfEmpty(Mono.just(DomainResult.error(UNAVAILABLE, "MCP_EMPTY")))
                    .onErrorReturn(TimeoutException.class, DomainResult.error(TIMEOUT, "MCP_TIMEOUT"))
                    .onErrorReturn(DomainResult.error(UNAVAILABLE, "MCP_UNAVAILABLE"))
                    .map(fact -> {
                        node.attr("reason",fact.errorCode()).end(fact.status().name());
                        result.set(fact);
                        return ToolResultBlock.text(fact.data() == null ? fact.status().name() : fact.data().toString());
                    }).doOnCancel(() -> node.end("CANCELLED"));
        });
    }
}
