package com.ai.agentlearning.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.ai.agentlearning.config.KnowledgeProperties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class KnowledgePolicyTest {
    static KnowledgeProperties settings(Map<String, Object> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("agent.knowledge", Bindable.of(KnowledgeProperties.class));
    }

    private final KnowledgeProperties properties = settings(Map.of("agent.knowledge.enabled", true,
            "agent.knowledge.url", "http://localhost/api/v1/knowledge/search",
            "agent.knowledge.client-key","test", "agent.knowledge.client-secret","dummy"));

    @ParameterizedTest
    @ValueSource(strings = {"平台退款多久到账？", "师傅上门怎么收费？", "安装服务保修多久？", "怎么申请售后？",
            "订单一般多久发货？", "师傅迟到了怎么赔偿？", "你好，如何申请退款？", "发货后还能改地址吗？"})
    void explicitPoliciesNeedEvidenceEvenIfUnknownIntentsUseAuto(String question) {
        var decision = KnowledgePolicy.resolve(question, new KnowledgeProperties.Policy(true, KnowledgeMode.AUTO, List.of()));
        assertEquals(KnowledgeMode.REQUIRED, decision.mode());
        assertTrue(decision.policyOnly());
    }

    @ParameterizedTest
    @ValueSource(strings = {"我的退款到账了吗？", "帮我查一下订单 A100", "工单 T-99 的进度", "我的订单为什么还没发货？",
            "查一下我的工单", "我的订单什么时候发货？", "我想查订单详情", "查询最近的订单和工单"})
    void personalLookupsDoNotTriggerAutomaticSearch(String question) {
        assertEquals(KnowledgeMode.AUTO, KnowledgePolicy.resolve(question, properties.policy()).mode());
    }

    @Test void distinguishMixedQuestionsFromPurePolicyAndExactGreetings() {
        for (String q : new String[]{"订单 A100 还能退款吗？", "查下工单 T-9，另外师傅上门怎么收费？", "我的订单还能退货吗？"}) {
            var mixed = KnowledgePolicy.resolve(q, properties.policy());
            assertEquals(KnowledgeMode.REQUIRED, mixed.mode());
            assertFalse(mixed.policyOnly());
        }
        assertEquals(KnowledgeMode.SKIP, KnowledgePolicy.resolve(" 你好！ ", properties.policy()).mode());
        assertEquals(KnowledgeMode.SKIP, KnowledgePolicy.resolve("谢谢你。", properties.policy()).mode());
        assertEquals(KnowledgeMode.REQUIRED, KnowledgePolicy.resolve("这种情况怎么办？", properties.policy()).mode());
        assertEquals(KnowledgeMode.AUTO, KnowledgePolicy.resolve("这种情况怎么办？",
                new KnowledgeProperties.Policy(true, KnowledgeMode.AUTO, List.of())).mode());
        assertEquals(KnowledgeMode.AUTO, KnowledgePolicy.resolve("平台退款多久到账？",
                new KnowledgeProperties.Policy(false, KnowledgeMode.REQUIRED, List.of())).mode());
    }

    @Test void disabledByDefaultAndRequiresAnEndpointWhenEnabled() {
        assertFalse(settings(Map.of()).enabled());
        assertThrows(RuntimeException.class, () -> settings(Map.of("agent.knowledge.enabled", true)));
        assertThrows(RuntimeException.class, () -> settings(Map.of("agent.knowledge.enabled", true,
                "agent.knowledge.url", "http://localhost/api/v1/knowledge/search")));
        assertThrows(RuntimeException.class, () -> settings(Map.of("agent.knowledge.top-k", 0)));
    }

    @Test void deferExplicitConditionalLookupsUntilTheManagerVerifiesTheCondition() {
        assertEquals(KnowledgeMode.AUTO, KnowledgePolicy.resolve(
                "先查订单 A100，如果已签收再查退款政策", properties.policy()).mode());
    }

    @Test void deploymentCanExtendMandatoryConsultationsWithoutChangingCode() {
        var configuration = settings(Map.of("agent.knowledge.policy.default-mode", "AUTO",
                "agent.knowledge.policy.required-terms", "上门费,空跑费"));
        assertEquals(KnowledgeMode.REQUIRED, KnowledgePolicy.resolve("什么是空跑费？", configuration.policy()).mode());
        assertEquals(KnowledgeMode.AUTO, KnowledgePolicy.resolve("别的问题", configuration.policy()).mode());
    }
}
