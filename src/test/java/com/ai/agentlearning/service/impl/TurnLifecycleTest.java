package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.entity.TurnExecution;
import com.ai.agentlearning.exception.SessionBusyException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TurnLifecycleTest {
    @Mock TurnRepository turns;
    @Mock ConversationSessionRepository sessions;
    @Mock SessionLock lock;
    @InjectMocks TurnTransactionServiceImpl service;

    @Test
    void staleAttemptCannotCommitEvenWithLocalLease() {
        var old = new TurnExecution("s","t",1);
        when(sessions.finishTurn("u",old,true)).thenReturn(false);
        assertThrows(SessionBusyException.class, () -> service.completeTurn("u",old,"old",lock,null));
        verifyNoInteractions(turns);
    }
}
