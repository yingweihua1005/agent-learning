package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class TurnMigrationConfigTest {
    @Test
    void existingSchemasRequireSeparateReleaseBeforeDroppingBindings() {
        assertDoesNotThrow(() -> TurnMigrationConfig.requireReady(null));
        assertThrows(IllegalStateException.class, () -> TurnMigrationConfig.requireReady("5"));
        assertThrows(IllegalStateException.class, () -> TurnMigrationConfig.requireReady("7"));
        assertDoesNotThrow(() -> TurnMigrationConfig.requireReady("8"));
    }
}
