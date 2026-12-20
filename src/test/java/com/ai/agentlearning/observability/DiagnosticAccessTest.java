package com.ai.agentlearning.observability;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticAccessTest {
    @Test void sharedSubjectRequiresIndependentOptIn() {
        assertFalse(new DiagnosticSettings(false,true,300,14).allows("ltm-tenant.user"));
        var settings = new DiagnosticSettings(true,false,300,14);
        assertFalse(settings.allows("agent-learning-user"));
        assertTrue(settings.allows("ltm-tenant.user"));
        assertTrue(new DiagnosticSettings(true,true,300,14).allows("agent-learning-user"));
    }
}
