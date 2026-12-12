package com.ai.agentlearning.config;

import org.flywaydb.core.api.MigrationVersion;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 空库允许直接初始化。存量库必须在停写窗口完成独立的对账和删表发布。 */
@Configuration
public class TurnMigrationConfig {
    @Bean
    FlywayMigrationStrategy turnMigrationStrategy() {
        return flyway -> {
            var current = flyway.info().current();
            requireReady(current == null ? null : current.getVersion().getVersion());
            flyway.migrate();
            var applied = flyway.info().current();
            if (applied == null) {
                throw new IllegalStateException("未初始化轮次表");
            }
            requireReady(applied.getVersion().getVersion());
        };
    }

    static void requireReady(String version) {
        if (version != null && MigrationVersion.fromVersion(version).compareTo(MigrationVersion.fromVersion("8")) < 0) {
            throw new IllegalStateException("存量库须先备份并离线迁移到 V7，对账后执行 V8，详见 README");
        }
    }
}
