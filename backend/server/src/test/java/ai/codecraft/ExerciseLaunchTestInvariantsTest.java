package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.common.AppProperties;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;

class ExerciseLaunchTestInvariantsTest {
    @Test
    @SuppressWarnings("unchecked")
    void runTestSyncCompletesDoneFutureInsteadOfHangingWhenDbUpdateFails() {
        UUID userId = UUID.randomUUID();
        UUID exId = UUID.randomUUID();
        ExerciseView active = new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1L,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now());

        JdbcClient jdbc = mock(JdbcClient.class);
        StatementSpec selectExerciseSpec = mock(StatementSpec.class);
        MappedQuerySpec<ExerciseView> mappedExerciseSpec = mock(MappedQuerySpec.class);
        when(selectExerciseSpec.params(any(Object[].class))).thenReturn(selectExerciseSpec);
        when(selectExerciseSpec.query(any(RowMapper.class))).thenReturn(mappedExerciseSpec);
        when(mappedExerciseSpec.optional()).thenReturn(Optional.of(active));

        StatementSpec insertRunSpec = mock(StatementSpec.class);
        when(insertRunSpec.params(any(Object[].class))).thenReturn(insertRunSpec);
        when(insertRunSpec.update()).thenReturn(1);

        StatementSpec updateRunSpec = mock(StatementSpec.class);
        when(updateRunSpec.params(any(Object[].class))).thenReturn(updateRunSpec);
        when(updateRunSpec.update()).thenThrow(new DataRetrievalFailureException("simulated DB failure"));

        when(jdbc.sql(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("FROM exercises")) {
                return selectExerciseSpec;
            }
            if (sql.contains("INSERT INTO test_runs")) {
                return insertRunSpec;
            }
            if (sql.contains("UPDATE test_runs")) {
                return updateRunSpec;
            }
            throw new IllegalStateException("Unexpected SQL: " + sql);
        });

        SandboxGateway sandbox = mock(SandboxGateway.class);
        doNothing().when(sandbox).runTest(anyString(), any(), any());
        SseHub sseHub = mock(SseHub.class);

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            ExerciseService svc = new ExerciseService(
                jdbc,
                mock(ProblemCatalog.class),
                sandbox,
                mock(RedisStateService.class),
                sseHub,
                mock(ModelConfigService.class),
                mock(ProxyTokenService.class),
                exec,
                new ObjectMapper(),
                new AppProperties(
                    "http://localhost:5173",
                    "problems",
                    "",
                    false,
                    "admin",
                    "admin",
                    null,
                    null,
                    null,
                    null
                )
            );

            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(() -> svc.runTestSync(userId, exId, 1L))
                    .isInstanceOf(CompletionException.class)
                    .hasMessageContaining("simulated DB failure")
            );
        }
    }
}
