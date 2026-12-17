package com.ai.agentlearning.config;

import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 兼容单服务配置。多服务场景按来源独立绑定账号与密钥，禁止跨来源继承授权。 */
@ConfigurationProperties("agent.mcp")
public record McpProperties(
        boolean enabled, String name, String url,
        @DefaultValue("10s") Duration timeout, @DefaultValue("5s") Duration initTimeout,
        Map<String, Long> userIds, String callerSecret, List<Client> clients,
        @DefaultValue("4") int startupMaxAttempts, @DefaultValue("1000") long startupBackoffMs,
        List<String> excludeTools) {

    public McpProperties {
        clients = clients == null ? List.of() : List.copyOf(clients);
        excludeTools = excludeTools == null ? List.of() : List.copyOf(excludeTools);
    }

    /** 在首次联网前检查整批配置。关闭开关时不要求提供任何连接信息。 */
    List<Client> configuredClients() {
        if (!enabled) return List.of();
        if (startupMaxAttempts < 1 || startupMaxAttempts > 6 || startupBackoffMs < 1
                || startupBackoffMs > 10_000 || timeout.toMillis() < 1 || initTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("MCP 启动次数应为 1~6，退避 1~10000ms，超时须为正");
        }
        var result = clients.isEmpty() ? List.of(new Client(name, url, userIds, callerSecret)) : clients;
        var ids = new HashSet<String>();
        for (Client client : result) {
            if (client.id() == null || !client.id().matches("[a-zA-Z0-9_-]{1,61}") || !ids.add(client.id())) {
                throw new IllegalArgumentException("MCP clientId 非法或重复");
            }
            if (!validUrl(client.url())) {
                throw new IllegalArgumentException("MCP HTTP(S) 地址无效，client=" + client.id());
            }
        }
        return result;
    }

    private static boolean validUrl(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url);
            return uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Override public String toString() { return "McpProperties[enabled=" + enabled + "]"; }

    public record Client(String id, String url, Map<String, Long> userIds, String callerSecret) {
        public Client {
            userIds = userIds == null ? Map.of() : Map.copyOf(userIds);
        }

        String toolPrefix() { return id + "__"; }

        @Override public String toString() { return "Client[id=" + id + "]"; }
    }
}
