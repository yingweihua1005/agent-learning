package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.exception.RequestConflictException;
import com.ai.agentlearning.service.RequestFingerprint;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TurnReplayTest {
    @Test
    void firstFrameLossRecoversSessionButRejectsChangedTextOrSession() {
        var request = new QuestionRequest(null, "问题", "key");
        Turn existing = new Turn();
        existing.setSessionId("s");
        existing.setRequestPayload(RequestFingerprint.payload(request));
        existing.setRequestHash(RequestFingerprint.hash(request, 1));
        existing.setStatus("SUCCEEDED");
        assertDoesNotThrow(() -> TurnTransactionServiceImpl.validate(existing, request));
        assertThrows(RequestConflictException.class, () -> TurnTransactionServiceImpl.validate(existing,
                new QuestionRequest("other", "问题", "key")));
        assertThrows(RequestConflictException.class, () -> TurnTransactionServiceImpl.validate(existing,
                new QuestionRequest("s", "换问题", "key")));
        existing.setStatus("DELETED");
        existing.setRequestHash(null);
        existing.setRequestPayload(null);
        assertThrows(ConversationNotFoundException.class, () -> TurnTransactionServiceImpl.validate(existing, request));
    }
}
