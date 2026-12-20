package com.ai.agentlearning.observability;

import com.ai.agentlearning.entity.TurnExecution;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttemptDiagnosticTest {
    private final DiagnosticWriter writer = mock(DiagnosticWriter.class);
    private final TurnExecution key = new TurnExecution("session","turn",3);
    private final AttemptDiagnostic diagnostic = new AttemptDiagnostic(new TurnTrace(100),writer,"u",key);

    @Test void releaseBeforeConfirmationDoesNotPublishAnUnconfirmedOutcome() {
        diagnostic.released();
        verifyNoInteractions(writer);
        diagnostic.confirmed("SUCCEEDED",null);
        diagnostic.confirmed("INTERRUPTED","CLIENT_DISCONNECTED");
        diagnostic.released();
        var recorded = ArgumentCaptor.forClass(TurnTrace.Snapshot.class);
        verify(writer,only()).submit(recorded.capture());
        assertEquals("SUCCEEDED",recorded.getValue().status());
        assertEquals(key,recorded.getValue().key());
    }

    @Test void failureToScheduleDiagnosticsCannotChangeTheAnswer() {
        doThrow(new IllegalStateException()).when(writer).submit(any());
        diagnostic.confirmed("FAILED","TIMEOUT");
        assertDoesNotThrow(diagnostic::released);
        verify(writer).submit(any());
    }
}
