package com.ai.agentlearning.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.ai.agentlearning.dto.QuestionRequest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RequestFingerprintTest {
    @Test
    void versionedHashExcludesRoutingAndIdentity() {
        var request = new QuestionRequest(null, "你好", "A");
        assertThat(RequestFingerprint.hash(request, 1))
                .isEqualTo("5bb04b3e077f37525b93f04e0e4e7e7910959f27c7e953dd90d14c6a74cd835b")
                .isEqualTo(RequestFingerprint.hash(new QuestionRequest("S", "你好", "B"), 1))
                .isNotEqualTo(RequestFingerprint.hash(new QuestionRequest(null, "你好\n", "A"), 1));
        assertThat(RequestFingerprint.hash(new QuestionRequest(null, "abc", null), 0))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void executionSnapshotsDoNotExposeCredentials() {
        var model = new com.ai.agentlearning.config.AgentProperties("secret", "private-host", "m", 1024);
        var settings = org.mockito.Mockito.mock(com.ai.agentlearning.config.ConcurrencyProperties.class);
        org.mockito.Mockito.when(settings.generationTimeout()).thenReturn(java.time.Duration.ofSeconds(30));
        var snapshot = new ExecutionSnapshotFactory(model, settings).snapshot();
        assertThat(snapshot.modelName()).isEqualTo("m");
        assertThat(snapshot.config()).contains("30000", "1024").doesNotContain("secret", "private-host");
    }

    @Test
    void canonicalJsonSortsNestedKeys() {
        assertThat(RequestFingerprint.json(Map.of("params", Map.of("z", 2, "a", 1))))
                .isEqualTo("{\"params\":{\"a\":1,\"z\":2}}");
    }
}
