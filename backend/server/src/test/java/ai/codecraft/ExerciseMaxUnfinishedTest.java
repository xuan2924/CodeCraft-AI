package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.CreateExerciseRequest;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.v1.WorkspaceSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class ExerciseMaxUnfinishedTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static AppProperties props(int maxUnfinished) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "",
            false,
            "admin",
            "admin-test-pass",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "key"),
            new AppProperties.Proxy(Duration.ofMinutes(30), "secret"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com", Duration.ofSeconds(10)),
            new AppProperties.Exercise(maxUnfinished)
        );
    }

    @Test
    void createEnforcesConfiguredMaxUnfinishedLimitWithUserRowLock() {
        UUID userId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "tok");
        FakeExerciseDb db = new FakeExerciseDb(userId);

        AppProperties properties = props(2);
        ProblemCatalog problems = new ProblemCatalog(properties, MAPPER);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        when(sandbox.pickNodeId()).thenReturn("default");
        when(sandbox.createWorkspace(anyString(), anyString(), anyString()))
            .thenReturn(WorkspaceSnapshot.newBuilder().setRevision(1).build());
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        when(modelConfigs.resolveDefaultPersonal(userId)).thenReturn(Optional.empty());

        ExerciseService service = new ExerciseService(
            db.jdbcClient(),
            problems,
            sandbox,
            mock(RedisStateService.class),
            mock(SseHub.class),
            modelConfigs,
            mock(ProxyTokenService.class),
            mock(ExecutorService.class),
            MAPPER,
            properties
        );

        var first = service.create(user, new CreateExerciseRequest("cart-total", null, "AUTO"));
        var second = service.create(user, new CreateExerciseRequest("cart-total", null, "AUTO"));
        assertThat(db.userLockAcquired).isTrue();
        assertThat(first.state()).isEqualTo("READY");
        assertThat(second.state()).isEqualTo("READY");

        assertThatThrownBy(() -> service.create(user, new CreateExerciseRequest("cart-total", null, "AUTO")))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.CONFLICT);

        // Ending one unfinished exercise frees a slot
        db.markEnded(first.id());
        var third = service.create(user, new CreateExerciseRequest("cart-total", null, "AUTO"));
        assertThat(third.state()).isEqualTo("READY");
    }

    private static final class FakeExerciseDb {
        private record Row(
            UUID id, UUID userId, String problemId, String problemTitle, String nodeId,
            String state, String stage, long revision, int durationSeconds,
            UUID modelId, String approvalMode, Instant createdAt, Instant updatedAt
        ) {}

        private final UUID existingUserId;
        private final List<Row> rows = new ArrayList<>();
        boolean userLockAcquired;

        FakeExerciseDb(UUID existingUserId) {
            this.existingUserId = existingUserId;
        }

        void markEnded(UUID exerciseId) {
            for (int i = 0; i < rows.size(); i++) {
                Row r = rows.get(i);
                if (r.id().equals(exerciseId)) {
                    rows.set(i, new Row(r.id(), r.userId(), r.problemId(), r.problemTitle(), r.nodeId(),
                        "ENDED", r.stage(), r.revision(), r.durationSeconds(), r.modelId(), r.approvalMode(),
                        r.createdAt(), Instant.now()));
                }
            }
        }

        JdbcClient jdbcClient() {
            return (JdbcClient) Proxy.newProxyInstance(
                JdbcClient.class.getClassLoader(),
                new Class<?>[]{JdbcClient.class},
                (proxy, method, args) -> {
                    if ("sql".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String sql) {
                        return statementSpec(sql, new ArrayList<>());
                    }
                    throw new UnsupportedOperationException("JdbcClient." + method.getName());
                });
        }

        private JdbcClient.StatementSpec statementSpec(String sql, List<Object> params) {
            return (JdbcClient.StatementSpec) Proxy.newProxyInstance(
                JdbcClient.StatementSpec.class.getClassLoader(),
                new Class<?>[]{JdbcClient.StatementSpec.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "param" -> {
                        params.add(args[0]);
                        yield proxy;
                    }
                    case "params" -> {
                        if (args.length == 1 && args[0] instanceof Object[] arr) {
                            params.addAll(Arrays.asList(arr));
                        } else {
                            params.addAll(Arrays.asList(args));
                        }
                        yield proxy;
                    }
                    case "update" -> executeUpdate(sql, params);
                    case "query" -> {
                        if (args.length == 1 && args[0] instanceof RowMapper<?> mapper) {
                            yield mappedQuerySpec(queryRows(sql, params, mapper));
                        }
                        if (args.length == 1 && args[0] instanceof Class<?> clazz) {
                            yield mappedQuerySpec(queryScalar(sql, params, clazz));
                        }
                        throw new UnsupportedOperationException("query overload");
                    }
                    default -> throw new UnsupportedOperationException("StatementSpec." + method.getName());
                });
        }

        private JdbcClient.MappedQuerySpec<?> mappedQuerySpec(List<?> result) {
            return (JdbcClient.MappedQuerySpec<?>) Proxy.newProxyInstance(
                JdbcClient.MappedQuerySpec.class.getClassLoader(),
                new Class<?>[]{JdbcClient.MappedQuerySpec.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "list" -> result;
                    case "optional" -> result.isEmpty() ? Optional.empty() : Optional.of(result.getFirst());
                    case "single" -> result.getFirst();
                    default -> throw new UnsupportedOperationException("MappedQuerySpec." + method.getName());
                });
        }

        private int executeUpdate(String sql, List<Object> params) {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.startsWith("INSERT INTO EXERCISES")) {
                Instant now = Instant.now();
                rows.add(new Row(
                    (UUID) params.get(0), (UUID) params.get(1), (String) params.get(2), (String) params.get(3),
                    (String) params.get(4), "READY", "BASE", (Long) params.get(5), (Integer) params.get(6),
                    (UUID) params.get(7), (String) params.get(8), now, now
                ));
                return 1;
            }
            throw new UnsupportedOperationException("Unhandled update: " + sql);
        }

        private List<?> queryScalar(String sql, List<Object> params, Class<?> clazz) {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.contains("FROM USERS WHERE ID = ? FOR UPDATE")) {
                UUID uid = (UUID) params.get(0);
                if (existingUserId.equals(uid)) {
                    userLockAcquired = true;
                    return List.of(uid);
                }
                return List.of();
            }
            if (norm.contains("SELECT COUNT(*) FROM EXERCISES WHERE USER_ID = ? AND STATE <> 'ENDED'")) {
                UUID uid = (UUID) params.get(0);
                int count = (int) rows.stream().filter(r -> r.userId().equals(uid) && !"ENDED".equals(r.state())).count();
                return List.of(count);
            }
            throw new UnsupportedOperationException("Unhandled scalar query: " + sql);
        }

        private List<?> queryRows(String sql, List<Object> params, RowMapper<?> mapper) throws Exception {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.contains("FROM EXERCISES WHERE ID = ? AND USER_ID = ?")) {
                UUID id = (UUID) params.get(0);
                UUID uid = (UUID) params.get(1);
                List<Row> matched = rows.stream().filter(r -> r.id().equals(id) && r.userId().equals(uid)).toList();
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < matched.size(); i++) {
                    out.add(mapper.mapRow(rowResultSet(matched.get(i)), i));
                }
                return out;
            }
            throw new UnsupportedOperationException("Unhandled row query: " + sql);
        }

        private static ResultSet rowResultSet(Row r) {
            return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getString" -> switch ((String) args[0]) {
                        case "id" -> r.id().toString();
                        case "user_id" -> r.userId().toString();
                        case "problem_id" -> r.problemId();
                        case "problem_title" -> r.problemTitle();
                        case "sandbox_node_id" -> r.nodeId();
                        case "state" -> r.state();
                        case "stage" -> r.stage();
                        case "selected_model_id" -> r.modelId() == null ? null : r.modelId().toString();
                        case "approval_mode" -> r.approvalMode();
                        default -> null;
                    };
                    case "getLong" -> r.revision();
                    case "getInt" -> r.durationSeconds();
                    case "getTimestamp" -> switch ((String) args[0]) {
                        case "created_at" -> Timestamp.from(r.createdAt());
                        case "updated_at" -> Timestamp.from(r.updatedAt());
                        default -> null;
                    };
                    default -> throw new UnsupportedOperationException("ResultSet." + method.getName());
                });
        }
    }
}
