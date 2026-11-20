package ai.codecraft.modules.workspace.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.codecraft.infrastructure.tasks.TaskWakeup;
import ai.codecraft.infrastructure.tasks.TaskWakeupPublisher;
import ai.codecraft.modules.workspace.gateway.SandboxWorkspaceGateway;
import ai.codecraft.modules.workspace.model.entity.ExerciseEntity;
import ai.codecraft.modules.workspace.model.entity.TestStopEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.junit.jupiter.api.Test;

class ControlPlaneAcceptanceTest {
    @Test void endReturnsTheCommittedProjectionWithoutProbingGo() {
        var store = mock(ExerciseTransactionService.class);
        var row = mock(ExerciseEntity.class);
        when(row.state()).thenReturn("CLOSING"); when(row.paths()).thenReturn("[]");
        when(store.find("session", "e")).thenReturn(row);
        var sandbox = mock(SandboxWorkspaceGateway.class, call -> { Thread.sleep(3000); return org.mockito.Answers.RETURNS_DEFAULTS.answer(call); }); var finals = mock(FinalizationStore.class);
        var service = new ExerciseService(store, sandbox, new ObjectMapper(), null, null, null, finals, null, mock(ExercisePauseStore.class), Clock.systemUTC());
        service.end("session", "e", "key", "credential"); // Warm DTO/Jackson/Mockito before timing the request path.
        org.junit.jupiter.api.Assertions.assertTimeout(java.time.Duration.ofMillis(200), () ->
            assertThat(service.end("session", "e", "key", "credential").state()).isEqualTo("CLOSING"));
        assertThat(service.recoveryEnd("session", "e", "key").state()).isEqualTo("CLOSING");
        verify(finals, times(2)).end("session", "e", "key", "credential"); verify(finals).recoveryEnd("session", "e", "key");
        verifyNoInteractions(sandbox);
    }
    @Test void stopOnlyPersistsIntentAndSignalsBackgroundRecovery() {
        var store = mock(TestTaskStore.class); var wakeups = mock(TaskWakeupPublisher.class);
        var pending = mock(TestStopEntity.class);
        when(store.acceptStop("session", "e", "t", "k", "c")).thenReturn(pending);
        when(store.acceptRecoveryStop("session", "e", "t", "k")).thenReturn(pending);
        var service = new TestTaskService(store, null, null, null, wakeups);
        org.junit.jupiter.api.Assertions.assertTimeout(java.time.Duration.ofMillis(200), () -> service.stop("session", "e", "t", "k", "c"));
        service.recoveryStop("session", "e", "t", "k");
        verify(store, times(2)).query("session", "e", "t"); verify(wakeups, times(2)).afterCommit(TaskWakeup.Lane.TEST_STOP);
    }
}
