package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.entity.TurnExecution;
import com.ai.agentlearning.exception.RequestConflictException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ExecutionSnapshotFactory;
import com.ai.agentlearning.service.RequestFingerprint;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TurnTransactionServiceImplTest {
    @Mock TurnRepository turns;
    @Mock ConversationSessionRepository sessions;
    @Mock ExecutionSnapshotFactory snapshots;
    @Mock SessionLock lock;
    @InjectMocks TurnTransactionServiceImpl service;

    @Test
    void cannotReadAnotherUsersSessionEvenWithKnownRequestKey() {
        when(sessions.existsByUser("other", "s")).thenReturn(false);
        assertThrows(com.ai.agentlearning.exception.ConversationNotFoundException.class,
                () -> service.lookup("other", new QuestionRequest("s","Q","r")));
        verifyNoInteractions(turns);
    }

    @Test
    void concurrentWinnerIsReplayedInsideTransaction() {
        var request = new QuestionRequest("s", "Q", "r");
        var row = new Turn();
        row.setSessionId("s");
        row.setTurnId("t");
        row.setAttemptNo(2);
        row.setStatus("SUCCEEDED");
        row.setAnswer("cached");
        row.setRequestPayload(RequestFingerprint.payload(request));
        row.setRequestHash(RequestFingerprint.hash(request,1));
        when(sessions.lockOwned("u","s")).thenReturn(true);
        when(lock.isOwner()).thenReturn(true);
        when(turns.findByUserAndRequestId("u","r")).thenReturn(row);
        var admission = service.begin("u","s",false,request,lock);
        assertEquals("cached", admission.answer());
        assertEquals(new TurnExecution("s","t",2), admission.execution());
        verify(turns, never()).restart(any(),any());
        verifyNoInteractions(snapshots);
    }

    @Test
    void retryReusesTurnAndCannotCrossLaterSuccess() {
        var req = new QuestionRequest("s","Q","r");
        Turn row = new Turn();
        row.setId(7L);
        row.setSessionId("s");
        row.setTurnId("t");
        row.setAttemptNo(1);
        row.setStatus("FAILED");
        row.setRequestPayload(RequestFingerprint.payload(req));
        row.setRequestHash(RequestFingerprint.hash(req, 1));
        when(sessions.lockOwned("u","s")).thenReturn(true);
        when(turns.findByUserAndRequestId("u","r")).thenReturn(row);
        when(lock.isOwner()).thenReturn(true);
        when(turns.hasLaterSuccess("s",7L)).thenReturn(true,false);
        assertThrows(RequestConflictException.class, () -> service.begin("u","s",false,req,lock));
        verify(turns, never()).save(any());
        var next = new TurnExecution("s","t",2);
        when(snapshots.snapshot()).thenReturn(new ExecutionSnapshotFactory.Snapshot("model","{}"));
        when(turns.restart(eq(row),any())).thenReturn(true);
        when(sessions.claimTurn("u", next)).thenReturn(true);
        assertEquals(next, service.begin("u","s",false,req,lock).execution());
        verify(turns, never()).save(any());
    }
}
