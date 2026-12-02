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
import ai.codecraft.copilot.CopilotDtos.BtwMessageView;
import ai.codecraft.copilot.CopilotDtos.MessageView;
import ai.codecraft.copilot.CopilotDtos.ToolCallRecord;
import ai.codecraft.copilot.CopilotStore;
import ai.codecraft.exercise.ExerciseDtos.CreateExerciseRequest;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.model.SecretCipher;
import ai.codecraft.model.SsrfGuard;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.v1.WorkspaceSnapshot;
import ai.codecraft.skill.SkillService;
import ai.codecraft.skill.SkillService.SkillMeta;
import ai.codecraft.skill.SkillService.SkillRequest;
import ai.codecraft.skill.SkillService.SkillView;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Integration tests against a real PostgreSQL 17 instance verifying the Flyway baseline plus append-only
 * migrations, ON DELETE CASCADE / SET NULL foreign keys, partial unique indexes, and CHECK constraints.
 */
class SchemaCascadeIntegrationTest {
    private static final String TEST_USER = "codecraft";
    private static final String TEST_PASS = "codecraft";
    private static final String TEST_DB = "codecraft_test";
    private static final Pattern CONTAINER_ID = Pattern.compile("(?m)^([0-9a-f]{64})\\s*$");

    private static String containerId;
    private static DriverManagerDataSource dataSource;
    private static JdbcClient jdbc;

    @BeforeAll
    static void startPostgresAndMigrate() throws Exception {
        String configuredUrl = System.getProperty("codecraft.test.jdbc.url",
            System.getenv().getOrDefault("CODECRAFT_TEST_JDBC_URL", ""));
        String jdbcUrl;
        if (!configuredUrl.isBlank()) {
            jdbcUrl = configuredUrl;
        } else {
            Assumptions.assumeTrue(isDockerAvailable(), "Docker is not available for PostgreSQL integration test");
            containerId = extractContainerId(runCmd(List.of(
                "docker", "run", "-d", "--rm",
                "-p", "127.0.0.1::5432",
                "-e", "POSTGRES_USER=" + TEST_USER,
                "-e", "POSTGRES_PASSWORD=" + TEST_PASS,
                "-e", "POSTGRES_DB=" + TEST_DB,
                "postgres:17"
            ), 300));
            Runtime.getRuntime().addShutdownHook(new Thread(SchemaCascadeIntegrationTest::stopContainer));

            String portMapping = runCmd(List.of("docker", "port", containerId, "5432/tcp")).trim();
            String[] lines = portMapping.split("\\R");
            String hostPort = lines[0].trim();
            int colon = hostPort.lastIndexOf(':');
            String port = hostPort.substring(colon + 1);
            jdbcUrl = "jdbc:postgresql://127.0.0.1:" + port + "/" + TEST_DB;
            waitForPostgres(jdbcUrl);
        }

        dataSource = new DriverManagerDataSource(jdbcUrl, TEST_USER, TEST_PASS);
        Flyway flyway = Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .cleanDisabled(false)
            .load();
        flyway.clean();
        var result = flyway.migrate();
        assertThat(result.migrationsExecuted).isEqualTo(3);
        jdbc = JdbcClient.create(dataSource);
    }

    @AfterAll
    static void stopContainer() {
        String cid = containerId;
        containerId = null;
        if (cid != null && !cid.isBlank()) {
            try {
                new ProcessBuilder("docker", "rm", "-f", cid).start().waitFor(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Best-effort cleanup of ephemeral container
            }
        }
    }

    @BeforeEach
    void truncateTables() {
        jdbc.sql("TRUNCATE TABLE users CASCADE").update();
        jdbc.sql("TRUNCATE TABLE model_configs CASCADE").update();
    }

    @Test
    void copilotStorePersistsAndReadsThinkingSignature() {
        UUID userId = insertUser("sig-user");
        UUID exerciseId = insertExercise(userId, "ACTIVE", null);
        UUID convId = insertConversation(exerciseId);
        UUID taskId = insertTask(exerciseId, convId, null, "MAIN", "RUNNING");

        CopilotStore store = new CopilotStore(jdbc, new ObjectMapper().findAndRegisterModules());
        store.commitAssistantTurnBatch(
            convId, taskId, "answer", "chain of thought", "sig-roundtrip",
            List.of(new ToolCallRecord("call-1", "read_file", "{\"path\":\"A.java\"}")),
            "ANTHROPIC", List.of(), null, null, null, null);

        MessageView assistant = store.listMessages(convId).stream()
            .filter(m -> "ASSISTANT".equals(m.role()))
            .findFirst().orElseThrow();
        assertThat(assistant.thinking()).isEqualTo("chain of thought");
        assertThat(assistant.thinkingSignature()).isEqualTo("sig-roundtrip");
    }

    @Test
    void migrationCreatesExpectedTablesAndZeroTriggers() {
        List<String> tables = jdbc.sql("""
            SELECT tablename FROM pg_tables
            WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
            ORDER BY tablename
            """)
            .query(String.class)
            .list();
        assertThat(tables).containsExactly(
            "command_runs",
            "copilot_btw_messages",
            "copilot_conversations",
            "copilot_followups",
            "copilot_messages",
            "copilot_tasks",
            "evaluation_reports",
            "exercises",
            "interviewer_messages",
            "llm_usage_logs",
            "model_configs",
            "test_runs",
            "user_skills",
            "users"
        );

        Integer triggerCount = jdbc.sql("""
            SELECT count(*) FROM information_schema.triggers WHERE trigger_schema = 'public'
            """).query(Integer.class).single();
        assertThat(triggerCount).isZero();
    }

    @Test
    void deletingUserAndExerciseCascadesAcrossAllDependentTables() {
        UUID user1 = insertUser("alice");
        UUID user2 = insertUser("bob");
        UUID personalModel = insertPersonalModel(user1, "MyModel");
        UUID skillId = insertSkill(user1, "java-perf");

        UUID ex1 = insertExercise(user1, "READY", personalModel);
        UUID ex2 = insertExercise(user2, "READY", null);

        UUID conv1 = insertConversation(ex1);
        UUID mainTask1 = insertTask(ex1, conv1, null, "MAIN", "COMPLETED");
        UUID subTask1 = insertTask(ex1, conv1, mainTask1, "SUBAGENT", "COMPLETED");
        insertMessage(conv1, 1, subTask1);
        insertFollowup(conv1);
        insertBtw(ex1, conv1);
        insertInterviewerMessage(ex1);
        insertTestRun(ex1, "PASSED");
        insertCommandRun(ex1, "EXITED");
        insertEvaluationReport(ex1);
        UUID usageEx1 = insertUsageLog(user1, ex1, personalModel, "PERSONAL", "OPENAI_CHAT");

        // Exercise-level delete cascades exercise children while preserving usage log with exercise_id = NULL
        jdbc.sql("DELETE FROM exercises WHERE id = ?").param(ex1).update();
        assertThat(countByExercise("test_runs", ex1)).isZero();
        assertThat(countByExercise("command_runs", ex1)).isZero();
        assertThat(countByExercise("copilot_conversations", ex1)).isZero();
        assertThat(countByExercise("copilot_tasks", ex1)).isZero();
        assertThat(countByConv("copilot_messages", conv1)).isZero();
        assertThat(countByConv("copilot_followups", conv1)).isZero();
        assertThat(countByExercise("copilot_btw_messages", ex1)).isZero();
        assertThat(countByExercise("interviewer_messages", ex1)).isZero();
        assertThat(countByExercise("evaluation_reports", ex1)).isZero();

        Integer remainingUsageWithNullExercise = jdbc.sql(
            "SELECT count(*) FROM llm_usage_logs WHERE id = ? AND exercise_id IS NULL")
            .param(usageEx1).query(Integer.class).single();
        assertThat(remainingUsageWithNullExercise).isEqualTo(1);

        // Re-create exercise under user1 and verify DELETE FROM users cascades everything for user1 only
        UUID ex1b = insertExercise(user1, "ACTIVE", personalModel);
        UUID conv1b = insertConversation(ex1b);
        insertTask(ex1b, conv1b, null, "MAIN", "RUNNING");
        insertTestRun(ex1b, "RUNNING");

        jdbc.sql("DELETE FROM users WHERE id = ?").param(user1).update();
        assertThat(countBy("model_configs", "owner_user_id", user1)).isZero();
        assertThat(countBy("user_skills", "id", skillId)).isZero();
        assertThat(countBy("exercises", "user_id", user1)).isZero();
        assertThat(countBy("llm_usage_logs", "user_id", user1)).isZero();
        assertThat(countByExercise("copilot_conversations", ex1b)).isZero();
        assertThat(countByExercise("copilot_tasks", ex1b)).isZero();
        assertThat(countByExercise("test_runs", ex1b)).isZero();

        // Unrelated user2 remains intact
        assertThat(countBy("exercises", "id", ex2)).isEqualTo(1);
    }

    @Test
    void copilotTasksPartialUniqueIndexBlocksConcurrentDuplicateActiveMainTasks() throws Exception {
        UUID userId = insertUser("carol");
        UUID exId = insertExercise(userId, "ACTIVE", null);
        UUID convId = insertConversation(exId);

        // Concurrent attempts to insert active MAIN task on same conversation: exactly 1 succeeds, 1 fails
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> insertActive = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                try {
                    insertTask(exId, convId, null, "MAIN", "RUNNING");
                    return true;
                } catch (DuplicateKeyException ex) {
                    return false;
                }
            };
            Future<Boolean> f1 = pool.submit(insertActive);
            Future<Boolean> f2 = pool.submit(insertActive);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            boolean r1 = f1.get(10, TimeUnit.SECONDS);
            boolean r2 = f2.get(10, TimeUnit.SECONDS);
            assertThat(r1 ^ r2).as("Exactly one concurrent active MAIN task must succeed").isTrue();
        }

        // WAITING_APPROVAL also conflicts with RUNNING
        assertThatThrownBy(() -> insertTask(exId, convId, null, "MAIN", "WAITING_APPROVAL"))
            .isInstanceOf(DuplicateKeyException.class);

        // SUBAGENT tasks can coexist while MAIN is active
        UUID mainId = jdbc.sql("""
            SELECT id FROM copilot_tasks WHERE conversation_id = ? AND kind = 'MAIN' AND state = 'RUNNING'
            """).param(convId).query(UUID.class).single();
        insertTask(exId, convId, mainId, "SUBAGENT", "RUNNING");

        // Completing the MAIN task allows starting a new MAIN task
        jdbc.sql("UPDATE copilot_tasks SET state = 'COMPLETED', finished_at = now() WHERE id = ?")
            .param(mainId).update();
        insertTask(exId, convId, null, "MAIN", "RUNNING");
    }

    @Test
    void testRunsAndCommandRunsEnforceSingleRunningPerExercise() {
        UUID userId = insertUser("dave");
        UUID exId = insertExercise(userId, "ACTIVE", null);

        UUID test1 = insertTestRun(exId, "RUNNING");
        assertThatThrownBy(() -> insertTestRun(exId, "RUNNING"))
            .isInstanceOf(DuplicateKeyException.class);
        jdbc.sql("UPDATE test_runs SET state = 'PASSED', finished_at = now() WHERE id = ?").param(test1).update();
        insertTestRun(exId, "RUNNING");

        UUID cmd1 = insertCommandRun(exId, "RUNNING");
        assertThatThrownBy(() -> insertCommandRun(exId, "RUNNING"))
            .isInstanceOf(DuplicateKeyException.class);
        jdbc.sql("UPDATE command_runs SET state = 'EXITED', finished_at = now() WHERE id = ?").param(cmd1).update();
        insertCommandRun(exId, "RUNNING");
    }

    @Test
    void userSkillsCaseInsensitiveUniqueAndModelConfigAndUsageLogCheckConstraintsWork() {
        UUID user1 = insertUser("eve");
        UUID user2 = insertUser("frank");

        // user_skills: case-insensitive per user
        insertSkill(user1, "Java-Perf");
        assertThatThrownBy(() -> insertSkill(user1, "java-perf"))
            .isInstanceOf(DuplicateKeyException.class);
        insertSkill(user2, "java-perf");

        // model_configs: PERSONAL requires owner_user_id and role_binding IS NULL
        assertThatThrownBy(() -> jdbc.sql("""
            INSERT INTO model_configs
              (id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv)
            VALUES (?, NULL, 'PERSONAL', NULL, 'BadPersonal', 'CUSTOM', 'OPENAI_CHAT', 'https://api.example.com', 'gpt-4o', ?, ?)
            """).params(UUID.randomUUID(), new byte[]{1}, new byte[]{2}).update())
            .isInstanceOf(DataAccessException.class);

        assertThatThrownBy(() -> jdbc.sql("""
            INSERT INTO model_configs
              (id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv)
            VALUES (?, ?, 'PERSONAL', 'INTERVIEWER', 'BadPersonalRole', 'CUSTOM', 'OPENAI_CHAT', 'https://api.example.com', 'gpt-4o', ?, ?)
            """).params(UUID.randomUUID(), user1, new byte[]{1}, new byte[]{2}).update())
            .isInstanceOf(DataAccessException.class);

        // model_configs: PLATFORM requires owner_user_id IS NULL and role_binding NOT NULL
        assertThatThrownBy(() -> jdbc.sql("""
            INSERT INTO model_configs
              (id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv)
            VALUES (?, ?, 'PLATFORM', 'INTERVIEWER', 'BadPlatformOwner', 'CUSTOM', 'OPENAI_CHAT', 'https://api.example.com', 'gpt-4o', ?, ?)
            """).params(UUID.randomUUID(), user1, new byte[]{1}, new byte[]{2}).update())
            .isInstanceOf(DataAccessException.class);

        assertThatThrownBy(() -> jdbc.sql("""
            INSERT INTO model_configs
              (id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv)
            VALUES (?, NULL, 'PLATFORM', NULL, 'BadPlatformNoRole', 'CUSTOM', 'OPENAI_CHAT', 'https://api.example.com', 'gpt-4o', ?, ?)
            """).params(UUID.randomUUID(), new byte[]{1}, new byte[]{2}).update())
            .isInstanceOf(DataAccessException.class);

        // Personal model name is case-insensitively unique per owner
        UUID validModel = insertPersonalModel(user1, "OpenAI-Main");
        assertThatThrownBy(() -> insertPersonalModel(user1, "openai-main"))
            .isInstanceOf(DuplicateKeyException.class);

        // llm_usage_logs.protocol CHECK constraint
        assertThatThrownBy(() -> insertUsageLog(user1, null, validModel, "PERSONAL", "INVALID_PROTOCOL"))
            .isInstanceOf(DataAccessException.class);
        insertUsageLog(user1, null, validModel, "PERSONAL", "ANTHROPIC");
    }

    @Test
    void recordUsagePersistsFailureOnlyProxyAttemptWithUnknownProtocol() {
        UUID userId = insertUser("usage-failure");
        AppProperties props = testProperties(1);
        ModelConfigService service = new ModelConfigService(jdbc, new SecretCipher(props), new SsrfGuard(props));

        // RATE_LIMITED happens before target resolution, so no ModelTarget exists for this attempt.
        service.recordUsage(userId, null, "PROXY", null, 0, 0, 0, 5, "RATE_LIMITED");

        var row = jdbc.sql("SELECT protocol, status, scope FROM llm_usage_logs WHERE user_id = ?")
            .param(userId)
            .query((rs, i) -> new String[]{rs.getString("protocol"), rs.getString("status"), rs.getString("scope")})
            .single();
        assertThat(row[0]).isEqualTo("UNKNOWN");
        assertThat(row[1]).isEqualTo("RATE_LIMITED");
        assertThat(row[2]).isEqualTo("PERSONAL");
    }

    @Test
    void lateWorkerCannotOverwriteInterruptedTaskAfterLeaseRecovery() {
        UUID userId = insertUser("lease-recovery");
        UUID exerciseId = insertExercise(userId, "ACTIVE", null);
        UUID convId = insertConversation(exerciseId);
        UUID recoveredTask = insertTask(exerciseId, convId, null, "MAIN", "RUNNING");
        CopilotStore store = new CopilotStore(jdbc, new ObjectMapper().findAndRegisterModules());

        assertThat(store.recoverExpiredMainTask(recoveredTask, convId, "lease expired")).isPresent();
        assertThat(store.findTask(recoveredTask).state()).isEqualTo("INTERRUPTED");

        // A late worker from the expired lease must not overwrite the recovered terminal state.
        store.updateTaskState(recoveredTask, "COMPLETED", "late result", null);
        assertThat(store.findTask(recoveredTask).state()).isEqualTo("INTERRUPTED");
        assertThat(store.findTask(recoveredTask).resultSummary()).isNull();

        // Active tasks still transition to terminal states normally.
        UUID activeTask = insertTask(exerciseId, convId, null, "MAIN", "RUNNING");
        store.updateTaskState(activeTask, "COMPLETED", "ok", null);
        assertThat(store.findTask(activeTask).state()).isEqualTo("COMPLETED");
    }

    @Test
    void exerciseServiceCreateEnforcesMaxUnfinishedLimitConcurrentlyOnPostgres() throws Exception {
        UUID userId = insertUser("grace");
        UserSession session = new UserSession(userId, "grace", "USER", "tok-grace");
        AppProperties props = testProperties(1);
        ObjectMapper mapper = new ObjectMapper();
        ProblemCatalog catalog = new ProblemCatalog(props, mapper);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        when(sandbox.pickNodeId()).thenReturn("default");
        when(sandbox.createWorkspace(anyString(), anyString(), anyString()))
            .thenReturn(WorkspaceSnapshot.newBuilder().setRevision(1).build());
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        when(modelConfigs.resolveDefaultPersonal(userId)).thenReturn(Optional.empty());

        ExerciseService service = new ExerciseService(
            jdbc, catalog, sandbox, mock(RedisStateService.class), mock(SseHub.class),
            modelConfigs, mock(ProxyTokenService.class), mock(ExecutorService.class), mapper, props
        );
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> attemptCreate = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                try {
                    tx.execute(status -> service.create(session, new CreateExerciseRequest("cart-total", null, "AUTO")));
                    return true;
                } catch (BusinessException ex) {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT);
                    return false;
                }
            };
            Future<Boolean> f1 = pool.submit(attemptCreate);
            Future<Boolean> f2 = pool.submit(attemptCreate);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            boolean r1 = f1.get(10, TimeUnit.SECONDS);
            boolean r2 = f2.get(10, TimeUnit.SECONDS);
            assertThat(r1 ^ r2).as("Exactly one concurrent exercise create must succeed under max-unfinished=1").isTrue();
        }

        // Ending the unfinished exercise allows creating a new one
        jdbc.sql("UPDATE exercises SET state = 'ENDED', ended_at = now() WHERE user_id = ?").param(userId).update();
        var second = tx.execute(status -> service.create(session, new CreateExerciseRequest("cart-total", null, "AUTO")));
        assertThat(second).isNotNull();
        assertThat(second.state()).isEqualTo("READY");
    }

    @Test
    void copilotStoreKeepsNewestSixtyBtwMessagesInChronologicalOrder() {
        UUID userId = insertUser("btw-history");
        UUID exId = insertExercise(userId, "ACTIVE", null);
        UUID convId = insertConversation(exId);
        CopilotStore store = new CopilotStore(jdbc, new ObjectMapper().findAndRegisterModules());

        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 1; i <= 65; i++) {
            jdbc.sql("""
                INSERT INTO copilot_btw_messages (id, exercise_id, conversation_id, role, content, created_at)
                VALUES (?, ?, ?, 'USER', ?, ?)
                """)
                .params(UUID.randomUUID(), exId, convId, "q" + i, Timestamp.from(base.plusSeconds(i)))
                .update();
        }

        List<BtwMessageView> messages = store.listBtw(convId);

        assertThat(messages).hasSize(60);
        assertThat(messages.getFirst().content()).isEqualTo("q6");
        assertThat(messages.getLast().content()).isEqualTo("q65");
        assertThat(messages).extracting(BtwMessageView::content)
            .containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(6, 65).mapToObj(i -> "q" + i).toList());
    }

    @Test
    void skillServiceKeepsNamesCaseInsensitiveValidatedAndIsolatedPerUser() {
        UUID userA = insertUser("skill-owner");
        UUID userB = insertUser("skill-other");
        UserSession sessionA = new UserSession(userA, "owner", "USER", "tok-a");
        UserSession sessionB = new UserSession(userB, "other", "USER", "tok-b");
        SkillService service = new SkillService(jdbc);

        SkillView zeta = service.create(sessionA, new SkillRequest("Zeta", "first", "body-z", true));
        service.create(sessionA, new SkillRequest("alpha", "second", "body-a", false));

        // list queries sort case-insensitively, matching the functional unique index.
        assertThat(service.list(sessionA)).extracting(SkillView::name)
            .containsExactly("alpha", "Zeta");
        assertThatThrownBy(() -> service.create(sessionA, new SkillRequest("zEtA", "dup", "body", true)))
            .isInstanceOf(BusinessException.class)
            .satisfies(ex -> assertThat(((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.CONFLICT));

        assertThat(service.listEnabledMeta(userA)).extracting(SkillMeta::name)
            .containsExactlyInAnyOrder("Zeta");
        assertThat(service.readEnabledContent(userA, "ZETA")).contains("body-z");
        assertThat(service.readEnabledContent(userB, "Zeta")).isEmpty();

        assertThatThrownBy(() -> service.update(
            sessionB, zeta.id(), new SkillRequest("Zeta", "hijack", "body", true)))
            .isInstanceOf(BusinessException.class)
            .satisfies(ex -> assertThat(((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> service.delete(sessionB, zeta.id()))
            .isInstanceOf(BusinessException.class)
            .satisfies(ex -> assertThat(((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND));

        assertThatThrownBy(() -> service.create(
            sessionA, new SkillRequest("bad\nname", "desc", "body", true)))
            .isInstanceOf(BusinessException.class)
            .satisfies(ex -> assertThat(((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> service.create(
            sessionA, new SkillRequest("too-big", "desc", "x".repeat(SkillService.MAX_CONTENT_CHARS + 1), true)))
            .isInstanceOf(BusinessException.class)
            .satisfies(ex -> assertThat(((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.BAD_REQUEST));

        SkillView max = service.create(
            sessionA, new SkillRequest("max-content", "desc", "x".repeat(SkillService.MAX_CONTENT_CHARS), true));
        assertThat(max.content()).hasSize(SkillService.MAX_CONTENT_CHARS);
        assertThat(service.readEnabledContent(userA, "max-content")).hasValueSatisfying(
            content -> assertThat(content).hasSize(SkillService.MAX_CONTENT_CHARS));
    }

    // --- Helpers ---

    private static AppProperties testProperties(int maxUnfinished) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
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

    private static UUID insertUser(String username) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, 'hash', 'USER')")
            .params(id, username).update();
        return id;
    }

    private static UUID insertPersonalModel(UUID ownerId, String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO model_configs
              (id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv)
            VALUES (?, ?, 'PERSONAL', NULL, ?, 'CUSTOM', 'OPENAI_CHAT', 'https://api.example.com', 'gpt-4o', ?, ?)
            """)
            .params(id, ownerId, name, new byte[]{1, 2}, new byte[]{3, 4}).update();
        return id;
    }

    private static UUID insertSkill(UUID userId, String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO user_skills (id, user_id, name, description, content)
            VALUES (?, ?, ?, 'desc', 'body')
            """).params(id, userId, name).update();
        return id;
    }

    private static UUID insertExercise(UUID userId, String state, UUID modelId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO exercises (id, user_id, problem_id, problem_title, state, selected_model_id)
            VALUES (?, ?, 'cart-total', 'Cart Total', ?, ?)
            """).params(id, userId, state, modelId).update();
        return id;
    }

    private static UUID insertConversation(UUID exerciseId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO copilot_conversations (id, exercise_id, title) VALUES (?, ?, 'Default')")
            .params(id, exerciseId).update();
        return id;
    }

    private static UUID insertTask(UUID exerciseId, UUID convId, UUID parentId, String kind, String state) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO copilot_tasks (id, exercise_id, conversation_id, parent_task_id, kind, state, prompt)
            VALUES (?, ?, ?, ?, ?, ?, 'do work')
            """).params(id, exerciseId, convId, parentId, kind, state).update();
        return id;
    }

    private static void insertMessage(UUID convId, int seq, UUID subagentTaskId) {
        jdbc.sql("""
            INSERT INTO copilot_messages (id, conversation_id, seq, role, content, subagent_task_id)
            VALUES (?, ?, ?, 'ASSISTANT', 'hi', ?)
            """).params(UUID.randomUUID(), convId, seq, subagentTaskId).update();
    }

    private static void insertFollowup(UUID convId) {
        jdbc.sql("INSERT INTO copilot_followups (id, conversation_id, prompt) VALUES (?, ?, 'next')")
            .params(UUID.randomUUID(), convId).update();
    }

    private static void insertBtw(UUID exerciseId, UUID convId) {
        jdbc.sql("""
            INSERT INTO copilot_btw_messages (id, exercise_id, conversation_id, role, content)
            VALUES (?, ?, ?, 'USER', 'side question')
            """).params(UUID.randomUUID(), exerciseId, convId).update();
    }

    private static void insertInterviewerMessage(UUID exerciseId) {
        jdbc.sql("""
            INSERT INTO interviewer_messages (id, exercise_id, mode, role, content)
            VALUES (?, ?, 'CLARIFY', 'USER', 'clarify')
            """).params(UUID.randomUUID(), exerciseId).update();
    }

    private static UUID insertTestRun(UUID exerciseId, String state) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO test_runs (id, exercise_id, target, revision, state)
            VALUES (?, ?, 'BASE', 1, ?)
            """).params(id, exerciseId, state).update();
        return id;
    }

    private static UUID insertCommandRun(UUID exerciseId, String state) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO command_runs (id, exercise_id, source, command, state, base_revision)
            VALUES (?, ?, 'USER', 'mvn test', ?, 1)
            """).params(id, exerciseId, state).update();
        return id;
    }

    private static void insertEvaluationReport(UUID exerciseId) {
        jdbc.sql("INSERT INTO evaluation_reports (exercise_id, state) VALUES (?, 'READY')")
            .param(exerciseId).update();
    }

    private static UUID insertUsageLog(UUID userId, UUID exerciseId, UUID modelId, String scope, String protocol) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO llm_usage_logs (id, user_id, exercise_id, model_config_id, scope, source, model_id, protocol)
            VALUES (?, ?, ?, ?, ?, 'COPILOT', 'gpt-4o', ?)
            """).params(id, userId, exerciseId, modelId, scope, protocol).update();
        return id;
    }

    private static int countByExercise(String table, UUID exerciseId) {
        return countBy(table, "exercise_id", exerciseId);
    }

    private static int countByConv(String table, UUID convId) {
        return countBy(table, "conversation_id", convId);
    }

    private static int countBy(String table, String column, UUID id) {
        Integer count = jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + column + " = ?")
            .param(id).query(Integer.class).single();
        return count == null ? 0 : count;
    }

    private static boolean isDockerAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    private static void waitForPostgres(String jdbcUrl) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try (Connection conn = DriverManager.getConnection(jdbcUrl, TEST_USER, TEST_PASS)) {
                if (conn.isValid(2)) {
                    return;
                }
            } catch (Exception ex) {
                last = ex;
                Thread.sleep(250);
            }
        }
        throw new IllegalStateException("PostgreSQL container did not become ready in time: " + jdbcUrl, last);
    }

    /**
     * Docker prints the container ID on stdout while pull progress goes to stderr. Keep the
     * streams separate and accept only a full 64-character ID so a cold-cache pull cannot
     * corrupt the ID (a merged multi-line value made `docker port` fail with "page not found").
     */
    static String extractContainerId(String dockerRunOutput) {
        Matcher matcher = CONTAINER_ID.matcher(dockerRunOutput);
        if (!matcher.find()) {
            throw new IllegalStateException(
                "Could not find a 64-character container id in docker run output: " + dockerRunOutput);
        }
        return matcher.group(1);
    }

    private static String runCmd(List<String> cmd) throws Exception {
        return runCmd(cmd, 30);
    }

    private static String runCmd(List<String> cmd, long timeoutSeconds) throws Exception {
        Process process = new ProcessBuilder(cmd).start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        try (ExecutorService drainers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Void> stdoutDrain = drainers.submit(() -> drain(process.getInputStream(), stdout));
            Future<Void> stderrDrain = drainers.submit(() -> drain(process.getErrorStream(), stderr));
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            stdoutDrain.get(5, TimeUnit.SECONDS);
            stderrDrain.get(5, TimeUnit.SECONDS);
            if (!finished) {
                throw new IllegalStateException("Command timed out " + cmd + ": " + stdout + stderr);
            }
            if (process.exitValue() != 0) {
                throw new IllegalStateException("Command failed " + cmd + ": " + stdout + stderr);
            }
        }
        return stdout.toString();
    }

    private static Void drain(InputStream stream, StringBuilder sink) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sink.append(line).append('\n');
            }
        }
        return null;
    }
}
