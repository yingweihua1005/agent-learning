package com.ai.agentlearning.config;

import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 从已发现的 SDK 工具装配 Agent。所有名称校验先于目标写入，注册过程不再发起网络请求。 */
@Slf4j
@Component
public final class McpToolRegistrar {
    private final McpClientRegistry registry;
    private final AtomicInteger registered;

    McpToolRegistrar(McpClientRegistry registry, MeterRegistry metrics) {
        this.registry = registry;
        this.registered = metrics.gauge("agent.mcp.registered.tools", new AtomicInteger());
    }

    /** 外层 schema 已隐藏 callerToken，授权检查须读取原始工具的保护标记。 */
    public static boolean requiresIdentity(AgentTool tool) {
        return tool instanceof IdentityGuardedTool wrapped && wrapped.requiresIdentity();
    }

    public void register(Toolkit target, List<String> exclusions) {
        int count = register(target, registry.all().keySet(), exclusions);
        registered.set(count);
        if (!registry.all().isEmpty()) {
            log.info("MCP 接入完成: clients={}, tools={}", registry.all().keySet(), count);
        }
    }

    /** 可对不同 Toolkit 选取不同来源，互不修改。完整名优先匹配，旧原名匹配所有选定来源。 */
    int register(Toolkit target, Collection<String> clientIds, List<String> exclusions) {
        var batch = new LinkedHashMap<String, AgentTool>();
        for (String id : clientIds) {
            var source = registry.all().get(id);
            if (source == null) throw new IllegalStateException("未配置 MCP 客户端：" + id);
            for (String name : source.toolkit().getToolNames()) {
                if (target.getTool(name) != null || batch.containsKey(name)) {
                    throw new IllegalStateException("MCP 工具重名：" + name);
                }
                var tool = source.toolkit().getTool(name);
                batch.put(name, new IdentityGuardedTool(tool, source.client()));
            }
        }

        var excluded = new LinkedHashSet<String>();
        for (String rule : exclusions) {
            if (batch.containsKey(rule)) {
                excluded.add(rule);
                continue;
            }
            var matches = clientIds.stream().map(id -> registry.all().get(id).client().toolPrefix() + rule)
                    .filter(batch::containsKey).toList();
            if (matches.isEmpty()) log.warn("exclude-tools 引用不存在的 MCP 工具 {}", rule);
            excluded.addAll(matches);
        }
        excluded.forEach(batch::remove);
        batch.values().forEach(target::registerAgentTool);
        return batch.size();
    }
}
