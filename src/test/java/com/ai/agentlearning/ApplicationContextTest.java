package com.ai.agentlearning;

import static org.junit.jupiter.api.Assertions.*;
import com.ai.agentlearning.memory.MemoryPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * Spring 上下文加载测试：验证短期记忆与长期记忆的所有 Bean 能正常装配。
 *
 * <p>覆盖：配置属性绑定、Redis stateStore、各中间件、Agent 装配、Controller 注入，
 * 以及长期记忆组件（存储、召回、蒸馏执行器、管理接口）。
 *
 * <p><b>为什么必须关掉 Flyway</b>：Flyway 在上下文启动时就要拿到真实数据库连接执行迁移，
 * 单元测试不应该依赖外部 MySQL。关闭后 Bean 装配仍会被完整校验——记忆组件依赖的
 * {@code JdbcTemplate}、{@code TransactionTemplate}、{@code MeterRegistry} 都由
 * Spring Boot 自动配置提供，与 Flyway 是否执行无关。
 *
 * <p>表结构本身由 {@code db/migration/V1–V10} 保证，另有启动时的迁移日志与端到端验证覆盖，
 * 不在本测试范围内。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "agent.model.base-url=http://localhost:9999/v1",
        "agent.model.api-key=test-key",
        "agent.model.model=test-model",
        // 不在单元测试里跑迁移：Flyway 需要真实连接，测试不应依赖外部 MySQL。
        "spring.flyway.enabled=false"
})
class ApplicationContextTest {

    @Test
    void bindsTheSameFieldNamesForModelAndForm(@Autowired MemoryPolicy policy) {
        assertTrue(policy.allowed("preference.language", "英文"));
        assertTrue(policy.allowed("profile.stack", "JavaScript"));
        assertFalse(policy.allowed("preference.language", "JavaScript"));
        assertTrue(policy.guide().contains("preference.language"));
    }
}
