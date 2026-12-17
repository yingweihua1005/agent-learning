package com.ai.agentlearning.config;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 只负责建连和发现。每个服务独占一个 Toolkit，连接随 Spring 容器释放。 */
@Slf4j
@Configuration(proxyBeanMethods = false)
class McpToolkitConfig {

    @Bean(destroyMethod = "close")
    McpClientRegistry mcpClientRegistry(McpProperties settings, MeterRegistry metrics) {
        var failures = metrics.counter("agent.mcp.connect.failure");
        Map<String, McpClientRegistry.Source> sources = new LinkedHashMap<>();
        try {
            for (var client : settings.configuredClients()) {
                Toolkit tools = registerWithRetry(client, settings);
                sources.put(client.id(), new McpClientRegistry.Source(client, tools));
            }
            return new McpClientRegistry(sources);
        } catch (RuntimeException failure) {
            failures.increment();
            McpClientRegistry.closeSources(sources.values());
            throw failure;
        }
    }

    /** 只重试启动阶段的暂时性网络错误。工具调用不经过这个方法。 */
    private Toolkit registerWithRetry(McpProperties.Client client, McpProperties settings) {
        RetryConfig policy = RetryConfig.custom()
                .maxAttempts(settings.startupMaxAttempts())
                .intervalFunction(IntervalFunction.ofExponentialBackoff(settings.startupBackoffMs(), 2.0))
                .retryOnException(McpToolkitConfig::isNetworkFailure)
                .build();
        Retry retry = Retry.of(client.id(), policy);
        retry.getEventPublisher().onRetry(event -> log.warn(
                "MCP 启动连接失败：client={} 重试序号={} 等待={}ms 异常类型={}",
                client.id(), event.getNumberOfRetryAttempts(), event.getWaitInterval().toMillis(),
                event.getLastThrowable().getClass().getSimpleName()));
        try {
            return retry.executeSupplier(() -> registerOnce(client, settings));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("MCP 工具注册失败，client=" + client.id(), failure);
        }
    }

    /** 每次重试都新建连接。SDK 保存模型名和远端原名，注册失败时也负责关闭本次连接。 */
    private Toolkit registerOnce(McpProperties.Client client, McpProperties settings) {
        var toolkit = new Toolkit();
        String prefix = client.toolPrefix();
        toolkit.registration()
                .mcpClient(new ValidatingMcpClient(createClient(client, settings), prefix))
                .mcpToolNamePrefix(prefix)
                .apply();
        return toolkit;
    }

    McpClientWrapper createClient(McpProperties.Client client, McpProperties settings) {
        return McpClientBuilder.create(client.id())
                .streamableHttpTransport(client.url())
                .timeout(settings.timeout())
                .initializationTimeout(settings.initTimeout())
                .buildSync();
    }

    /**
     * 沿 SDK 与 Reactor 的包装异常识别连接拒绝、断连、域名解析失败和超时。
     * @param failure 启动异常
     * @return 仅暂时性网络故障允许重试，配置、协议和工具定义错误直接失败
     */
    private static boolean isNetworkFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketException || cause instanceof UnknownHostException
                    || cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException
                    || cause instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
