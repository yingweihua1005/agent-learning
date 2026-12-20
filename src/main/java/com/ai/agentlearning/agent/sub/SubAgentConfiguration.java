package com.ai.agentlearning.agent.sub;

import com.ai.agentlearning.agent.delegation.ManagedSubAgentTool;
import com.ai.agentlearning.agent.orchestration.ManagerProperties;
import com.ai.agentlearning.agent.sub.order.OrderAgent;
import com.ai.agentlearning.agent.sub.ticket.TicketAgent;
import com.ai.agentlearning.config.McpProperties;
import com.ai.agentlearning.config.McpToolRegistrar;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 子助手的装配入口。每个 Bean 代表一个可供主助手委派的领域能力。	装配子 Agent 及其工具
 * 启动时只选定工具范围。每次委派仍由 DomainAgentFactory 创建独立会话和运行实例。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SubAgentProperties.class)
@RequiredArgsConstructor
public class SubAgentConfiguration {
    private final SubAgentProperties agents;
    private final McpProperties settings;
    private final Toolkit mcpCatalog;
    private final DomainAgentFactory factory;
    private final ManagerProperties manager;
    private final MeterRegistry metrics;

    @Bean
    ManagedSubAgentTool orderAgentTool() {
        return delegate(OrderAgent.DOMAIN, agents.order().mcpClient());
    }

    @Bean
    ManagedSubAgentTool ticketAgentTool() {
        return delegate(TicketAgent.DOMAIN, agents.ticket().mcpClient());
    }

    private ManagedSubAgentTool delegate(Domain domain, String source) {
        var queries = select(mcpCatalog, settings, domain, source);
        return new ManagedSubAgentTool(domain, queries, factory, manager.taskTimeout(), metrics);
    }

    /** 从受信任的来源选取领域工具。多个来源时不猜测默认服务，不跨来源拼装或共用签名。 */
    static List<AgentTool> select(Toolkit catalog, McpProperties settings, Domain domain, String source) {
        if (!settings.enabled()) return List.of();
        List<String> ids = settings.clients().isEmpty() ? List.of(settings.name()) :
                settings.clients().stream().map(McpProperties.Client::id).toList();
        if ((source == null || source.isBlank()) && ids.size() == 1) source = ids.getFirst();
        if (source == null || !ids.contains(source)) {
            throw new IllegalArgumentException("请明确配置 " + domain.name() + " 对应的 MCP 客户端");
        }
        // 复用 MCP 分支的客户端命名空间和已完成排除过滤、身份包装的目录。
        // 两个领域都是“本人数据”的只读查询助手。无需在 Agent 内逐个登记工具或重复描述参数。
        String prefix = source + "__";
        return catalog.getToolNames().stream()
                .filter(name -> name.startsWith(prefix))
                .map(catalog::getTool)
                .filter(McpToolRegistrar::requiresIdentity)
                .filter(AgentTool::isReadOnly)
                .toList();
    }
}
