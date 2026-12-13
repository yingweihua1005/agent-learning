package com.example.agentlearning;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * Spring 上下文加载测试：验证短期记忆的所有 Bean 能正常装配。
 *
 * <p>覆盖：配置属性绑定、Redis stateStore、各中间件、Agent 装配、Controller 注入。
 * Redis/MySQL 用懒连接，启动阶段不发起真实网络调用，因此不需要真实服务在线。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "agent.model.base-url=http://localhost:9999/v1",
        "agent.model.api-key=test-key",
        "agent.model.model=test-model"
})
class ApplicationContextTest {

    @Test
    void contextLoads() {
        // 上下文能起来即证明装配无误。
    }
}
