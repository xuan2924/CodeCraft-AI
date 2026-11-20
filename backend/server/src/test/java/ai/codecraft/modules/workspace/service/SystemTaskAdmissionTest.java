package ai.codecraft.modules.workspace.service;

import static org.assertj.core.api.Assertions.assertThat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.modules.workspace.gateway.SandboxWorkspaceGateway;
import ai.codecraft.workspace.v1.StopTaskResponse;
import ai.codecraft.modules.identity.service.IdentitySecrets;
import ai.codecraft.modules.identity.service.IdentityTransactionService;
import ai.codecraft.modules.workspace.model.entity.ExerciseEntity;
import ai.codecraft.modules.workspace.model.entity.FinalizationEntity;
import ai.codecraft.modules.workspace.model.entity.FinalTaskAuthorityEntity;
import ai.codecraft.modules.workspace.model.entity.ProblemVersionEntity;
import ai.codecraft.modules.workspace.model.entity.TestTaskEntity;
import ai.codecraft.modules.workspace.model.entity.TestStopEntity;
import ai.codecraft.modules.workspace.model.entity.WorkspaceControlEntity;
import ai.codecraft.modules.workspace.repository.ExerciseRepository;
import ai.codecraft.modules.workspace.repository.FinalizationRepository;
import ai.codecraft.modules.workspace.repository.ProblemRepository;
import ai.codecraft.modules.workspace.repository.TaskStreamRepository;
import ai.codecraft.modules.workspace.repository.TestTaskRepository;
import ai.codecraft.modules.workspace.repository.WorkspaceWriteRepository;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class SystemTaskAdmissionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:10:00Z");

    @Test
    void cancellationRechecksDispatchGenerationAfterAcquiringCoordinationLock() {
        Fixture fixture = new Fixture();
        when(fixture.writes.lock("exercise")).thenAnswer(call -> {
            // The caller's undispatched observation is stale by lock acquisition.
            fixture.row = fixture.task(true, "OLD_HOST");
            return fixture.control;
        });
        SandboxWorkspaceGateway sandbox = mock(SandboxWorkspaceGateway.class);
        when(sandbox.stopSystemTask(fixture.row)).thenReturn(StopTaskResponse.newBuilder()
            .setCancelledBeforeRegistration(true).setHostEpoch("NEW_HOST").build());
        new TestTaskCoordinator(fixture.store, sandbox, mock(WorkspaceCoordinationStore.class), mock(WorkspaceWriteCoordinator.class)).stopSystem(fixture.row);
        assertFalse(fixture.store.find("task").quiescent());
        assertEquals("INTERRUPTED", fixture.store.find("task").state());
    }

    @Test
    void manualStopRecoveryCannotReleaseOldGenerationFromSystemCancellationTombstone() {
        Fixture fixture = new Fixture();
        fixture.row = fixture.task(true, "OLD_HOST");
        SandboxWorkspaceGateway sandbox = mock(SandboxWorkspaceGateway.class);
        when(sandbox.queryStop(fixture.row)).thenReturn(StopTaskResponse.newBuilder()
            .setCancelledBeforeRegistration(true).setHostEpoch("NEW_HOST").build());
        TestTaskCoordinator coordinator = new TestTaskCoordinator(fixture.store, sandbox, mock(WorkspaceCoordinationStore.class), mock(WorkspaceWriteCoordinator.class));
        coordinator.tryStop(new TestStopEntity("stop", "task", 3, NOW, "PENDING", false));
        assertFalse(fixture.store.find("task").quiescent());
        assertEquals("INTERRUPTED", fixture.store.find("task").state());
    }

    @Test
    void sameGenerationCancellationCanConfirmQuiescence() {
        Fixture fixture = new Fixture();
        fixture.row = fixture.task(true, "SAME_HOST");
        SandboxWorkspaceGateway sandbox = mock(SandboxWorkspaceGateway.class);
        when(sandbox.queryStop(fixture.row)).thenReturn(StopTaskResponse.newBuilder()
            .setCancelledBeforeRegistration(true).setHostEpoch("SAME_HOST").build());
        new TestTaskCoordinator(fixture.store, sandbox, mock(WorkspaceCoordinationStore.class), mock(WorkspaceWriteCoordinator.class))
            .tryStop(new TestStopEntity("stop", "task", 3, NOW, "PENDING", false));
        assertEquals(true, fixture.store.find("task").quiescent());
        assertEquals("STOPPED", fixture.store.find("task").state());
    }

    @Test
    void systemDispatchExpiresAtBudgetEqualityWithoutOpeningTheGate() {
        Fixture fixture = new Fixture();
        when(fixture.finals.authority("task")).thenReturn(new FinalTaskAuthorityEntity("task", "final", "final", NOW));
        when(fixture.finals.find("exercise")).thenReturn(new FinalizationEntity("final", "exercise", 4L, 7L, NOW.minusSeconds(600), NOW,
            3, 600, 5, 30, 1, "task", null, "PENDING", null, null, true));
        assertFalse(fixture.store.claim(fixture.row, "A".repeat(26)));
        assertFalse(fixture.store.find("task").dispatched());
        assertEquals("INTERRUPTED", fixture.store.find("task").state());
    }

    @Test
    void retiredHistoryCannotReturnPrivateBodiesOrAcceptDelayedObservations() throws Exception {
        Fixture fixture = new Fixture();
        fixture.store.systemCancelledBeforeRegistration("task", "host");
        var result = JsonMapper.builder().addModule(new JavaTimeModule()).build().readValue(fixture.row.snapshot(),
            ai.codecraft.modules.workspace.model.dto.TestTaskResponse.class);
        when(fixture.tasks.retired("task")).thenReturn(true);
        fixture.store.observe(fixture.row, result, 1000, "stream", 1);
        org.mockito.Mockito.verify(fixture.tasks, org.mockito.Mockito.times(1)).observed(eq("task"), anyString(), anyBoolean(), anyString());
        org.mockito.Mockito.verify(fixture.tasks, org.mockito.Mockito.never()).updateGoVersion(anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString(), org.mockito.ArgumentMatchers.anyLong());
        when(fixture.identity.authorizePrivateDelivery("session")).thenReturn(new ai.codecraft.modules.identity.model.dto.SessionAuthorizationDTO("user", "USER", false, 1, NOW.plusSeconds(60)));
        var failure = org.junit.jupiter.api.Assertions.assertThrows(ai.codecraft.common.exception.BusinessException.class,
            () -> fixture.store.query("session", "exercise", "task"));
        assertEquals("TEST_HISTORY_PRUNED", failure.code());
        assertEquals(410, failure.status());
    }

    @Test
    void persistedOwnerRecoveryUsesSystemCancellationWithoutGrantingPageAuthority() {
        Fixture fixture = new Fixture();
        fixture.row = fixture.task(true, "SAME_HOST");
        SandboxWorkspaceGateway sandbox = mock(SandboxWorkspaceGateway.class);
        when(sandbox.queryStop(fixture.row)).thenReturn(StopTaskResponse.getDefaultInstance());
        when(sandbox.stopSystemTask(fixture.row)).thenReturn(StopTaskResponse.newBuilder().setCancelledBeforeRegistration(true).setHostEpoch("SAME_HOST").build());
        new TestTaskCoordinator(fixture.store, sandbox, mock(WorkspaceCoordinationStore.class), mock(WorkspaceWriteCoordinator.class))
            .tryStop(new TestStopEntity("stop", "task", 3, NOW, "PENDING", true));
        assertEquals(true, fixture.store.find("task").quiescent());
        org.mockito.Mockito.verify(sandbox).stopSystemTask(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(sandbox, org.mockito.Mockito.never()).stopTask(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test void firstDispatchUsesStatusEpochWithoutPhysicalInventory() {
        var task = new Fixture().task(false, null);
        var store = mock(TestTaskStore.class);
        var sandbox = mock(SandboxWorkspaceGateway.class);
        String epoch = "A".repeat(26);
        when(sandbox.executionHostEpoch("workspace")).thenReturn(epoch);
        when(store.claim(task, epoch)).thenReturn(true);
        when(store.find(task.id())).thenReturn(task);
        when(sandbox.startTest(task, null)).thenThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException());
        var worker = new TestTaskCoordinator(store, sandbox, null, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> worker.observe(task)).isInstanceOf(io.grpc.StatusRuntimeException.class);
        org.mockito.Mockito.verify(sandbox).startTest(task, null);
        org.mockito.Mockito.verify(sandbox, org.mockito.Mockito.never()).inventoryFor(anyString(), anyString(), anyString());
        worker.close();
    }

    @Test void offlineExpiryCommitsQuiescenceBeforeAnyGoProbe() {
        var fixture = new Fixture();
        var sandbox = mock(SandboxWorkspaceGateway.class);
        new TestTaskCoordinator(fixture.store, sandbox, null, null).observe(fixture.row);
        assertThat(fixture.row.state()).isEqualTo("INTERRUPTED");
        assertThat(fixture.row.quiescent()).isTrue();
        assertThat(fixture.row.dispatched()).isFalse();
        org.mockito.Mockito.verifyNoInteractions(sandbox);
    }

    private static final class Fixture {
        final IdentityTransactionService identity = mock(IdentityTransactionService.class);
        final TestTaskRepository tasks = mock(TestTaskRepository.class);
        final WorkspaceWriteRepository writes = mock(WorkspaceWriteRepository.class);
        final FinalizationRepository finals = mock(FinalizationRepository.class);
        final WorkspaceControlEntity control = new WorkspaceControlEntity("exercise", 1, 4L, "FROZEN", null, null, "final");
        TestTaskEntity row = task(false, null);
        final TestTaskStore store;

        Fixture() {
            ExerciseRepository exercises = mock(ExerciseRepository.class);
            ProblemRepository problems = mock(ProblemRepository.class);
            when(exercises.find("exercise")).thenReturn(new ExerciseEntity("exercise", "user", "problem", "workspace", "prepare", "FINAL_TESTING", 7L,
                "[]", 1, NOW.minusSeconds(600), NOW.minusSeconds(600), NOW.minusSeconds(300), null, "USER_ENDED", null));
            when(problems.find("problem")).thenReturn(new ProblemVersionEntity("problem", "cart", "1", "a".repeat(64), "sha256:" + "b".repeat(64), "linux/amd64", "{}"));
            when(tasks.find("task")).thenAnswer(call -> row);
            when(tasks.lock("task")).thenAnswer(call -> row);
            when(writes.lock("exercise")).thenReturn(control);
            doAnswer(call -> {
                row = new TestTaskEntity(row.id(), row.executionInstanceId(), row.exerciseId(), row.workspaceInstanceId(), row.revision(), row.gateEpoch(), row.notAfter(),
                    row.target(), call.getArgument(1), row.dispatched(), call.getArgument(2), call.getArgument(3), row.hostEpoch(), row.stateVersion());
                return null;
            }).when(tasks).observed(eq("task"), anyString(), anyBoolean(), anyString());
            store = new TestTaskStore(new ai.codecraft.modules.workspace.config.ExecutionProperties(4), identity, mock(IdentitySecrets.class), exercises, writes, tasks, problems,
                Clock.fixed(NOW, ZoneOffset.UTC), JsonMapper.builder().addModule(new JavaTimeModule()).build(), mock(TaskStreamRepository.class),
                mock(TaskStreamPublisher.class), finals,
                new ai.codecraft.modules.workspace.config.StorageProperties(512L * 1024 * 1024, 256L * 1024 * 1024, 20), mock(WorkspaceMaintenanceStore.class), mock(StorageCapacityStore.class));
        }

        TestTaskEntity task(boolean dispatched, String host) {
            return new TestTaskEntity("task", "execution", "exercise", "workspace", 7, 4, NOW, "base", "ACCEPTED", dispatched, false, null, host, 0);
        }
    }
}
