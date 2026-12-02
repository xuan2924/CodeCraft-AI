package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.CreateExerciseRequest;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.UpdateSettingsRequest;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ExerciseStore;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.SandboxRouter;
import ai.codecraft.sandbox.v1.WorkspaceSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ExerciseTxRouterAndStateMachineTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static AppProperties props(String problemsDir, String nodes, String rpcKey) {
        return new AppProperties(
            "http://localhost:5173",
            problemsDir,
            "",
            false,
            "admin",
            "admin-test-pass",
            new AppProperties.Sandbox(nodes, rpcKey),
            new AppProperties.Proxy(Duration.ofMinutes(30), "proxy-secret"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com", Duration.ofSeconds(10)),
            new AppProperties.Exercise(5)
        );
    }

    @Test
    void endRejectsReadyToEndedAndUpdateSettingsRejectsEndedAndEnforcesControlToken() {
        UUID userId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "tok");
        InMemoryExerciseDb db = new InMemoryExerciseDb(userId);
        UUID exId = db.insertRow("READY", "BASE");

        AppProperties properties = props("problems", "default@127.0.0.1:19090", "rpc-secret-xyz");
        ProblemCatalog problems = new ProblemCatalog(properties, MAPPER);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        when(redis.verifyControl(exId, userId, "valid-tok")).thenReturn(1L);
        when(redis.verifyControl(exId, userId, "bad-tok"))
            .thenThrow(new BusinessException(ErrorCode.STALE_CONTROL, "stale"));

        ExerciseService service = new ExerciseService(
            db.jdbcClient(), problems, sandbox, redis, mock(SseHub.class),
            mock(ModelConfigService.class), mock(ProxyTokenService.class),
            mock(ExecutorService.class), MAPPER, properties
        );

        // 1. READY -> ENDED must be rejected with CONFLICT and leave state READY
        assertThatThrownBy(() -> service.end(user, exId, "valid-tok"))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.CONFLICT);
        assertThat(db.stateOf(exId)).isEqualTo("READY");
        verify(redis, never()).enqueueReport(any(), any());

        // 2. updateSettings enforces control token when READY/ACTIVE
        assertThatThrownBy(() -> service.updateSettings(user, exId, "bad-tok", new UpdateSettingsRequest(null, "ASK")))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.STALE_CONTROL);
        assertThat(db.approvalModeOf(exId)).isEqualTo("AUTO");

        ExerciseView updatedReady = service.updateSettings(
            user, exId, "valid-tok", new UpdateSettingsRequest(null, "ASK"));
        assertThat(updatedReady.approvalMode()).isEqualTo("ASK");

        // 3. READY -> ACTIVE -> ENDED works, then updateSettings after ENDED is rejected
        ExerciseView started = service.start(user, exId, "valid-tok");
        assertThat(started.state()).isEqualTo("ACTIVE");

        ExerciseView ended = service.end(user, exId, "valid-tok");
        assertThat(ended.state()).isEqualTo("ENDED");
        // Ticket 13 semantics: END preserves the control lease so the holder can retryReport after ENDED.
        verify(redis, never()).releaseControl(exId);
        verify(redis).enqueueReport(exId, userId);

        assertThatThrownBy(() -> service.updateSettings(user, exId, "valid-tok", new UpdateSettingsRequest(null, "AUTO")))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.CONFLICT);
        assertThat(db.approvalModeOf(exId)).isEqualTo("ASK");
    }

    @Test
    void createCompensatesRemoteWorkspaceOnDbFailureAndKeepsGrpcAndRedisOutOfTx() throws Exception {
        // Verify ExerciseService methods do not declare @Transactional (external gRPC/Redis stay outside tx)
        assertThat(ExerciseService.class.getMethod("create", UserSession.class, CreateExerciseRequest.class)
            .isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(ExerciseService.class.getMethod("start", UserSession.class, UUID.class, String.class)
            .isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(ExerciseService.class.getMethod("advanceChallenge", UserSession.class, UUID.class, String.class)
            .isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(ExerciseService.class.getMethod("end", UserSession.class, UUID.class, String.class)
            .isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(ExerciseStore.class.getMethod("insertCreatedExercise",
                UUID.class, UUID.class, String.class, String.class, String.class,
                long.class, int.class, UUID.class, String.class, int.class)
            .isAnnotationPresent(Transactional.class)).isTrue();
        assertThat(ExerciseStore.class.getMethod("markActiveIfReady", UUID.class, UUID.class)
            .isAnnotationPresent(Transactional.class)).isTrue();
        assertThat(ExerciseStore.class.getMethod("advanceToChallenge", UUID.class, UUID.class)
            .isAnnotationPresent(Transactional.class)).isTrue();
        assertThat(ExerciseStore.class.getMethod("markEndedAndQueueReport", UUID.class, UUID.class)
            .isAnnotationPresent(Transactional.class)).isTrue();
        assertThat(ExerciseStore.class.getMethod("updateSettings", UUID.class, UUID.class, UpdateSettingsRequest.class)
            .isAnnotationPresent(Transactional.class)).isTrue();

        UUID userId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "bob", "USER", "tok");
        InMemoryExerciseDb db = new InMemoryExerciseDb(userId);
        db.failOnInsert = true;

        AppProperties properties = props("problems", "node-a@127.0.0.1:19091", "rpc-secret-xyz");
        ProblemCatalog problems = new ProblemCatalog(properties, MAPPER);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        when(sandbox.pickNodeId()).thenReturn("node-a");
        AtomicBoolean txActiveDuringCreateWorkspace = new AtomicBoolean(true);
        AtomicReference<String> createdExerciseId = new AtomicReference<>();
        when(sandbox.createWorkspace(eq("node-a"), anyString(), eq("cart-total"))).thenAnswer(inv -> {
            txActiveDuringCreateWorkspace.set(TransactionSynchronizationManager.isActualTransactionActive());
            createdExerciseId.set(inv.getArgument(1, String.class));
            return WorkspaceSnapshot.newBuilder().setRevision(1).build();
        });
        doNothing().when(sandbox).deleteWorkspace(anyString(), anyString());

        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        when(modelConfigs.resolveDefaultPersonal(userId)).thenReturn(Optional.empty());

        ExerciseService service = new ExerciseService(
            db.jdbcClient(), problems, sandbox, mock(RedisStateService.class), mock(SseHub.class),
            modelConfigs, mock(ProxyTokenService.class), mock(ExecutorService.class), MAPPER, properties
        );

        assertThatThrownBy(() -> service.create(user, new CreateExerciseRequest("cart-total", null, "AUTO")))
            .isInstanceOf(DataRetrievalFailureException.class);
        assertThat(txActiveDuringCreateWorkspace.get()).isFalse();
        assertThat(createdExerciseId.get()).isNotBlank();
        verify(sandbox).deleteWorkspace("node-a", createdExerciseId.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sandboxRouterSupports1And2NodeAffinityWithoutPrefixCollisionOrFallbackAndMasksRpcKey() throws Exception {
        // 1. Single node without prefix defaults to "default"
        SandboxRouter single = new SandboxRouter(props("problems", "127.0.0.1:19091", "super-secret-rpc-key-999"));
        try {
            assertThat(single.pickNodeId()).isEqualTo("default");
            assertThat(single.blocking("default")).isNotNull();

            Field interceptorField = SandboxRouter.class.getDeclaredField("authAndTraceInterceptor");
            interceptorField.setAccessible(true);
            ClientInterceptor interceptor = (ClientInterceptor) interceptorField.get(single);
            assertThat(interceptor.toString()).doesNotContain("super-secret-rpc-key-999");
        } finally {
            single.shutdown();
        }

        // 2. Multi-node without nodeId@ prefix must NOT collide on "default" or leak channels
        SandboxRouter multiNoPrefix = new SandboxRouter(
            props("problems", "127.0.0.1:19091,127.0.0.1:19092", "rpc-secret"));
        try {
            String first = multiNoPrefix.pickNodeId();
            String second = multiNoPrefix.pickNodeId();
            assertThat(first).isNotEqualTo(second);
            assertThat(multiNoPrefix.pickNodeId()).isEqualTo(first);

            Field channelsField = SandboxRouter.class.getDeclaredField("channels");
            channelsField.setAccessible(true);
            Map<String, ManagedChannel> channels = (Map<String, ManagedChannel>) channelsField.get(multiNoPrefix);
            assertThat(channels).hasSize(2);
            assertThat(channels.get(first)).isNotSameAs(channels.get(second));
            assertThat(multiNoPrefix.blocking(first).getChannel().authority()).isEqualTo("127.0.0.1:19091");
            assertThat(multiNoPrefix.blocking(second).getChannel().authority()).isEqualTo("127.0.0.1:19092");
        } finally {
            multiNoPrefix.shutdown();
        }

        // 3. Explicit 2-node affinity routing and unknown/unreachable node error containing nodeId
        SandboxRouter twoNodes = new SandboxRouter(
            props("problems", "node-a@127.0.0.1:19091,node-b@127.0.0.1:19092", "rpc-secret"));
        try {
            assertThat(twoNodes.pickNodeId()).isEqualTo("node-a");
            assertThat(twoNodes.pickNodeId()).isEqualTo("node-b");
            assertThat(twoNodes.blocking("node-a").getChannel().authority()).isEqualTo("127.0.0.1:19091");
            assertThat(twoNodes.blocking("node-b").getChannel().authority()).isEqualTo("127.0.0.1:19092");

            assertThatThrownBy(() -> twoNodes.blocking("node-missing"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.errorCode()).isEqualTo(ErrorCode.SANDBOX_ERROR);
                    assertThat(be.getMessage()).contains("node-missing");
                });

            SandboxGateway gateway = new SandboxGateway(twoNodes);
            assertThatThrownBy(() -> gateway.getWorkspace("node-b", "ex-1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.errorCode()).isEqualTo(ErrorCode.SANDBOX_ERROR);
                    assertThat(be.getMessage()).contains("node-b");
                });
        } finally {
            twoNodes.shutdown();
        }

        // 4. Duplicate explicit nodeId is rejected cleanly
        assertThatThrownBy(() -> new SandboxRouter(
            props("problems", "node-a@127.0.0.1:19091,node-a@127.0.0.1:19092", "rpc-secret")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("node-a");
    }

    @Test
    void problemCatalogReloadIsThreadSafeUnderConcurrentReads(@TempDir Path tempDir) throws Exception {
        for (String id : List.of("alpha", "beta", "gamma")) {
            Path pdir = tempDir.resolve(id);
            Files.createDirectories(pdir);
            Files.writeString(pdir.resolve("problem.json"),
                "{\"id\":\"" + id + "\",\"title\":\"" + id + "\",\"durationSeconds\":1800}",
                StandardCharsets.UTF_8);
            Files.writeString(pdir.resolve("README.md"), "# " + id, StandardCharsets.UTF_8);
        }
        ProblemCatalog catalog = new ProblemCatalog(props(tempDir.toString(), "default@127.0.0.1:9090", "k"), MAPPER);

        int threads = 8;
        int iterations = 150;
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int idx = t;
                tasks.add(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < iterations; i++) {
                        if (idx % 2 == 0) {
                            catalog.reload();
                        } else {
                            assertThat(catalog.list()).hasSize(3);
                            assertThat(catalog.require("beta").summary().id()).isEqualTo("beta");
                        }
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = tasks.stream().map(pool::submit).toList();
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
    }

    private static final class InMemoryExerciseDb {
        private static final class Row {
            final UUID id;
            final UUID userId;
            final String problemId;
            final String problemTitle;
            final String nodeId;
            String state;
            String stage;
            long revision;
            int durationSeconds;
            Instant startedAt;
            Instant endedAt;
            UUID modelId;
            String approvalMode;
            Instant createdAt;
            Instant updatedAt;

            Row(UUID id, UUID userId, String problemId, String problemTitle, String nodeId,
                String state, String stage, long revision, int durationSeconds,
                UUID modelId, String approvalMode) {
                this.id = id;
                this.userId = userId;
                this.problemId = problemId;
                this.problemTitle = problemTitle;
                this.nodeId = nodeId;
                this.state = state;
                this.stage = stage;
                this.revision = revision;
                this.durationSeconds = durationSeconds;
                this.modelId = modelId;
                this.approvalMode = approvalMode;
                this.createdAt = Instant.now();
                this.updatedAt = Instant.now();
            }
        }

        private final UUID userId;
        private final List<Row> rows = new ArrayList<>();
        boolean failOnInsert;

        InMemoryExerciseDb(UUID userId) {
            this.userId = userId;
        }

        UUID insertRow(String state, String stage) {
            UUID id = UUID.randomUUID();
            rows.add(new Row(id, userId, "cart-total", "Cart", "default", state, stage, 1L, 2700, null, "AUTO"));
            return id;
        }

        String stateOf(UUID id) {
            return rows.stream().filter(r -> r.id.equals(id)).findFirst().orElseThrow().state;
        }

        String approvalModeOf(UUID id) {
            return rows.stream().filter(r -> r.id.equals(id)).findFirst().orElseThrow().approvalMode;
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
                if (failOnInsert) {
                    throw new DataRetrievalFailureException("simulated DB insert failure");
                }
                rows.add(new Row(
                    (UUID) params.get(0), (UUID) params.get(1), (String) params.get(2), (String) params.get(3),
                    (String) params.get(4), "READY", "BASE", (Long) params.get(5), (Integer) params.get(6),
                    (UUID) params.get(7), (String) params.get(8)));
                return 1;
            }
            if (norm.startsWith("UPDATE EXERCISES SET STATE = 'ACTIVE'")) {
                UUID id = (UUID) params.get(0);
                Row r = findRow(id);
                if (!"READY".equals(r.state)) {
                    return 0;
                }
                r.state = "ACTIVE";
                r.startedAt = Instant.now();
                r.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("UPDATE EXERCISES SET STATE = 'ENDED'")) {
                UUID id = (UUID) params.get(0);
                Row r = findRow(id);
                if (!"ACTIVE".equals(r.state)) {
                    return 0;
                }
                r.state = "ENDED";
                r.endedAt = Instant.now();
                r.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("UPDATE EXERCISES SET SELECTED_MODEL_ID")) {
                UUID modelId = (UUID) params.get(0);
                String mode = (String) params.get(1);
                UUID id = (UUID) params.get(2);
                Row r = findRow(id);
                if ("ENDED".equals(r.state)) {
                    return 0;
                }
                r.modelId = modelId;
                r.approvalMode = mode;
                r.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("INSERT INTO EVALUATION_REPORTS")) {
                return 1;
            }
            throw new UnsupportedOperationException("Unhandled update: " + sql);
        }

        private List<?> queryScalar(String sql, List<Object> params, Class<?> clazz) {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.contains("FROM USERS WHERE ID = ? FOR UPDATE")) {
                UUID uid = (UUID) params.get(0);
                return userId.equals(uid) ? List.of(uid) : List.of();
            }
            if (norm.contains("SELECT COUNT(*) FROM EXERCISES WHERE USER_ID = ? AND STATE <> 'ENDED'")) {
                UUID uid = (UUID) params.get(0);
                int count = (int) rows.stream().filter(r -> r.userId.equals(uid) && !"ENDED".equals(r.state)).count();
                return List.of(count);
            }
            throw new UnsupportedOperationException("Unhandled scalar query: " + sql);
        }

        private List<?> queryRows(String sql, List<Object> params, RowMapper<?> mapper) throws Exception {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.contains("FROM EXERCISES WHERE ID = ? AND USER_ID = ?")) {
                UUID id = (UUID) params.get(0);
                UUID uid = (UUID) params.get(1);
                List<Row> matched = rows.stream().filter(r -> r.id.equals(id) && r.userId.equals(uid)).toList();
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < matched.size(); i++) {
                    out.add(mapper.mapRow(rowResultSet(matched.get(i)), i));
                }
                return out;
            }
            throw new UnsupportedOperationException("Unhandled row query: " + sql);
        }

        private Row findRow(UUID id) {
            return rows.stream().filter(r -> r.id.equals(id)).findFirst().orElseThrow();
        }

        private static ResultSet rowResultSet(Row r) {
            return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getString" -> switch ((String) args[0]) {
                        case "id" -> r.id.toString();
                        case "user_id" -> r.userId.toString();
                        case "problem_id" -> r.problemId;
                        case "problem_title" -> r.problemTitle;
                        case "sandbox_node_id" -> r.nodeId;
                        case "state" -> r.state;
                        case "stage" -> r.stage;
                        case "selected_model_id" -> r.modelId == null ? null : r.modelId.toString();
                        case "approval_mode" -> r.approvalMode;
                        default -> null;
                    };
                    case "getLong" -> r.revision;
                    case "getInt" -> r.durationSeconds;
                    case "getTimestamp" -> switch ((String) args[0]) {
                        case "started_at" -> r.startedAt == null ? null : Timestamp.from(r.startedAt);
                        case "ended_at" -> r.endedAt == null ? null : Timestamp.from(r.endedAt);
                        case "created_at" -> Timestamp.from(r.createdAt);
                        case "updated_at" -> Timestamp.from(r.updatedAt);
                        default -> null;
                    };
                    default -> throw new UnsupportedOperationException("ResultSet." + method.getName());
                });
        }
    }
}
