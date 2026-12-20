package com.ai.agentlearning.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.ai.agentlearning.config.KnowledgeProperties;
import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.token.TokenCounter;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 手动运行 mvn -Dtest=KnowledgeBaseServiceIT test。使用平台已有的公开知识，不建库、不写入文档。 */
class KnowledgeBaseServiceIT {
    @EnableConfigurationProperties({KnowledgeProperties.class, TokenBudgetProperties.class})
    static class Settings {}

    @Test void verifyRealRetrievalInBothLayers() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(Settings.class, TokenCounter.class, HttpRagSearchClient.class, KnowledgeRecall.class)
                .withBean(ObjectMapper.class, () -> new ObjectMapper())
                .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("agent.knowledge.enabled=true")
                .run(ctx -> {
                    var settings = ctx.getBean(KnowledgeProperties.class);
                    var timeout = settings.timeout().plus(Duration.ofSeconds(2));
                    var recall = ctx.getBean(KnowledgeRecall.class);
                    var context = RuntimeContext.builder().userId("agent-learning-user").put("turnId","kb-check").build();
                    var run = recall.prepare(context,"平台退款到账时间是多久？").block(timeout);
                    assertEquals(KnowledgeResult.FOUND, run.prefetch());
                    assertTrue(run.contextText().contains("kb-ord-refund-002"), "预检索未命中退款到账知识");
                    var tool = new KnowledgeTools(recall);
                    var request = ToolCallParam.builder().runtimeContext(context)
                            .input(Map.of("query","二次上门收费吗？")).build();
                    var result = tool.callAsync(request).block(timeout);
                    assertEquals("FOUND", ((TextBlock) result.getOutput().getFirst()).getText());
                    assertTrue(run.contextText().contains("kb-log-stock-002"), "补查未命中二次上门知识");
                    assertTrue(run.contextText().contains("kb-ord-refund-002"));
                    System.out.println("真实知识检索通过，预检索 kb-ord-refund-002，工具补查 kb-log-stock-002");
                });
    }
}
