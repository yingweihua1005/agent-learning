package com.ai.agentlearning.config;

import com.ai.agentlearning.observability.TurnTrace;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;
/**
 * 负责包装 MCP 工具，管理用户身份、授权和签名
 * 一个 SDK 工具对应一个不可变来源。schema 在注册时处理，身份与轮次在调用时读取。
 *ManagedSubAgentTool 负责将子 Agent 封装成工具，管理任务委派
 */

final class IdentityGuardedTool implements AgentTool {
    static final Object TOKEN_KEY = new Object();
    private static final Set<String> MANAGED = Set.of("callerToken", "traceId");
    private final AgentTool delegate;
    private final McpProperties.Client client;
    private final boolean guarded;
    private final boolean traced;

    IdentityGuardedTool(AgentTool delegate, McpProperties.Client client) {
        this.delegate = delegate;
        this.client = client;
        var fields = delegate.getParameters().get("properties");
        guarded = fields instanceof Map<?, ?> map && map.containsKey("callerToken");
        traced = fields instanceof Map<?, ?> map && map.containsKey("traceId");
    }

    /** 对模型只展示业务参数，同时去掉 required 约束，保留原始定义供其他工具集复用。 */
    @Override
    public Map<String, Object> getParameters() {
        var schema = new LinkedHashMap<>(delegate.getParameters());
        if (schema.get("properties") instanceof Map<?, ?> fields) {
            var visible = new LinkedHashMap<>(fields);
            visible.keySet().removeAll(MANAGED);
            schema.put("properties", visible);
        }
        if (schema.get("required") instanceof List<?> required) {
            schema.put("required", required.stream().filter(key -> !MANAGED.contains(key)).toList());
        }
        return schema;
    }

    /** 拒绝未绑定身份。即使是公共工具也不能透传模型自填的签名或追踪号。 */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.deferContextual(view -> {
            var tool = view.getOrDefault(TurnTrace.Node.class,TurnTrace.OFF);
            if (tool != TurnTrace.OFF) return invoke(param,tool);
            var direct = TurnTrace.from(param.getRuntimeContext()).child("TOOL",getName());
            return invoke(param,direct).doOnNext(r -> direct.end(r.getState().name()))
                    .doOnError(direct::error).doFinally(direct::terminal);
        });
    }

    private Mono<ToolResultBlock> invoke(ToolCallParam param, TurnTrace.Node tool) {
        var context = param.getRuntimeContext();
        var auth = tool.child("MCP_AUTH","工具身份授权").attr("client",client.id());
        String token = guarded && context != null ? McpCallerToken.forSubject(context.getUserId(), client) : null;
        if (guarded && token == null) {
            auth.end("DENIED");
            return Mono.just(ToolResultBlock.text("当前账号未获此工具的访问授权").withState(ToolResultState.DENIED));
        }
        auth.end(guarded ? "SUCCESS" : "SKIPPED");
        var input = new LinkedHashMap<>(param.getInput() == null ? Map.<String, Object>of() : param.getInput());
        input.keySet().removeAll(MANAGED);
        if (traced && context != null && context.get("turnId") instanceof String turn && !turn.isBlank()) {
            input.put("traceId", turn);
        }
        // Reactor Context 只属于本次订阅。签名不进模型消息、共享字段或 SDK 的输入调试日志。
        return delegate.callAsync(ToolCallParam.builder(param).input(input).build())
                .contextWrite(ctx -> ctx.put(TurnTrace.Node.class,tool))
                .contextWrite(ctx -> token == null ? ctx.delete(TOKEN_KEY) : ctx.put(TOKEN_KEY, token));
    }

    boolean requiresIdentity() { return guarded; }

    @Override public String getName() { return delegate.getName(); }
    @Override public String getDescription() { return delegate.getDescription(); }
    @Override public Map<String, Object> getOutputSchema() { return delegate.getOutputSchema(); }
    @Override public Boolean getStrict() { return delegate.getStrict(); }
    @Override public boolean isReadOnly() { return delegate.isReadOnly(); }
    @Override public boolean isReturnDirect() { return delegate.isReturnDirect(); }
    @Override public boolean isTimeoutManaged() { return delegate.isTimeoutManaged(); }
}
