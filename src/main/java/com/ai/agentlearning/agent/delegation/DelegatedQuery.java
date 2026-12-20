package com.ai.agentlearning.agent.delegation;

import static com.ai.agentlearning.agent.delegation.AgentStatus.*;

import com.ai.agentlearning.agent.sub.Domain;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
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
    private final boolean detail;
    private final QueryEvidence evidence;
    private final AtomicReference<DomainResult> result;

    DelegatedQuery(AgentTool signed, Domain domain, boolean detail, QueryEvidence evidence,
                   AtomicReference<DomainResult> result) {
        this.evidence = evidence;
        this.signed = signed;
        this.domain = domain;
        this.detail = detail;
        this.result = result;
    }

    @Override public String getName() { return signed.getName(); }
    @Override public String getDescription() { return signed.getDescription(); }
    @Override public Map<String, Object> getParameters() { return signed.getParameters(); }
    @Override public boolean isReadOnly() { return true; }

    @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.defer(() -> {
            // 一个委派代表一个查询目标。多个独立目标由 Manager 分开委派，避免后一个结果覆盖前一个。
            // 子 Toolkit 显式串行，先完成的有效操作只读一次，即使模型重复请求也不会重放 MCP。
            if (result.get() != null) return Mono.just(ToolResultBlock.error("该任务已有结果，请结束本次查询"));
            Object value = param.getInput().get(domain.argument());
            if (detail && (!(value instanceof String id) || id.isBlank() || id.length() > 80)) {
                return Mono.just(ToolResultBlock.error("缺少有效编号，请追问"));
            }
            String expected = detail ? (String) value : null;
            if (detail && !evidence.allows(domain.idField(), expected)) {
                result.set(DomainResult.error(NEED_INPUT, "UNVERIFIED_ID"));
                return Mono.just(ToolResultBlock.text("NEED_INPUT"));
            }
            var context = param.getRuntimeContext();
            log.info("工具调用 turnId={} taskId={} tool={}", context.get("turnId"), context.get("taskId"), getName());
            Map<String, Object> args = detail ? Map.of(domain.argument(), expected) : Map.of();
            return signed.callAsync(ToolCallParam.builder(param).input(args).build())
                    .map(block -> DomainResult.read(domain, expected, block))
                    .switchIfEmpty(Mono.just(DomainResult.error(UNAVAILABLE, "MCP_EMPTY")))
                    .onErrorReturn(TimeoutException.class, DomainResult.error(TIMEOUT, "MCP_TIMEOUT"))
                    .onErrorReturn(DomainResult.error(UNAVAILABLE, "MCP_UNAVAILABLE"))
                    .map(fact -> {
                        result.set(fact);
                        return ToolResultBlock.text(fact.data() == null ? fact.status().name() : fact.data().toString());
                    });
        });
    }
}
