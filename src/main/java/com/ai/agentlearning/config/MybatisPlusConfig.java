package com.ai.agentlearning.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 的 Mapper 扫描配置。
 *
 * <p>显式声明扫描包而不是依赖 starter 的自动扫描：Mapper 接口一旦被移动到别的包，
 * 这里会立刻暴露出来（启动即失败），而不是等到运行时才报「找不到 Mapper」。
 * 本分支没有分页查询，因此不注册分页拦截器，也就不需要引入 jsqlparser 依赖。
 */
@Configuration
@MapperScan("com.ai.agentlearning.mapper")
public class MybatisPlusConfig {
}
