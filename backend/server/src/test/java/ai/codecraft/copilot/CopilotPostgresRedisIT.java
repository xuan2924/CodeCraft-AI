package ai.codecraft.copilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.copilot.CopilotDtos.ConversationView;
import ai.codecraft.copilot.CopilotDtos.MessageView;
import ai.codecraft.copilot.CopilotDtos.TaskView;
import ai.codecraft.copilot.CopilotDtos.ToolCallRecord;
import ai.codecraft.copilot.CopilotStore.ToolResultDraft;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileContentView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.RedisPubSubConfig;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.skill.SkillService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Real PostgreSQL + Redis contract integration test (opt-in via CODECRAFT_IT_PG_URL & CODECRAFT_IT_REDIS_HOST).
 * Verifies real SELECT ... FOR UPDATE row locking, Spring @Transactional rollback, Redis Pub/Sub STOP, and lease recovery.
 */
class CopilotPostgresRedisIT {
    private static AnnotationConfigApplicationContext ctx;
    private static CopilotStore store;
    private static JdbcClient jdbc;
    private static RedisStateService redis;
    private static ControlBus controlBus;
    private static SseHub sseHub;
    private static ObjectMapper mapper;
    private static final AtomicReference<Instant> CLOCK_NOW = new AtomicReference<>(Instant.now());

    @Configuration
    @EnableTransactionManagement
    static class TestInfraConfig {
        @Bean
        DataSource dataSource() {
            DriverManagerDataSource ds = new DriverManagerDataSource();
            ds.setDriverClassName("org.postgresql.Driver");
            ds.setUrl(System.getenv("CODECRAFT_IT_PG_URL"));
            ds.setUsername(Optional.ofNullable(System.getenv("CODECRAFT_IT_PG_USER")).orElse("codecraft"));
            ds.setPassword(Optional.ofNullable(System.getenv("CODECRAFT_IT_PG_PASS")).orElse("codecraft"));
            return ds;
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        JdbcClient jdbcClient(DataSource ds) {
            return JdbcClient.create(ds);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }

        @Bean
        CopilotStore copilotStore(JdbcClient jdbcClient, ObjectMapper om) {
            return new CopilotStore(jdbcClient, om);
        }

        @Bean(destroyMethod = "destroy")
        LettuceConnectionFactory redisConnectionFactory() {
            String host = System.getenv("CODECRAFT_IT_REDIS_HOST");
            int port = Integer.parseInt(Optional.ofNullable(System.getenv("CODECRAFT_IT_REDIS_PORT")).orElse("6379"));
            LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port));
            f.afterPropertiesSet();
            return f;
        }

        @Bean
        StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory f) {
            return new StringRedisTemplate(f);
        }

        @Bean
        RedisStateService redisStateService(StringRedisTemplate tpl) {
            return new RedisStateService(tpl);
        }

        @Bean
        ControlBus controlBus(RedisStateService r, ObjectMapper om) {
            return new ControlBus(r, om);
        }

        @Bean
        SseHub sseHub(RedisStateService r, ObjectMapper om) {
            return new SseHub(r, om);
        }

        @Bean
        RedisPubSubConfig redisPubSubConfig() {
            return new RedisPubSubConfig();
        }

        @Bean
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor redisPubSubExecutor(
            RedisPubSubConfig cfg
        ) {
            return cfg.redisPubSubExecutor();
        }

        @Bean
        org.springframework.data.redis.listener.RedisMessageListenerContainer redisListenerContainer(
            RedisPubSubConfig cfg,
            LettuceConnectionFactory f,
            SseHub sse,
            ControlBus bus,
            org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor redisPubSubExecutor
        ) {
            return cfg.redisListenerContainer(f, sse, bus, redisPubSubExecutor);
        }

        @Bean
        Clock clock() {
            return new Clock() {
                @Override
                public ZoneOffset getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return CLOCK_NOW.get();
                }
            };
        }
    }

    @BeforeAll
    static void setupInfra() {
        String pgUrl = System.getenv("CODECRAFT_IT_PG_URL");
        String redisHost = System.getenv("CODECRAFT_IT_REDIS_HOST");
        Assumptions.assumeTrue(pgUrl != null && !pgUrl.isBlank() && redisHost != null && !redisHost.isBlank(),
            "Skipping real Docker Postgres/Redis IT (set CODECRAFT_IT_PG_URL and CODECRAFT_IT_REDIS_HOST)");

        ctx = new AnnotationConfigApplicationContext(TestInfraConfig.class);
        DataSource ds = ctx.getBean(DataSource.class);
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        store = ctx.getBean(CopilotStore.class);
        jdbc = ctx.getBean(JdbcClient.class);
        redis = ctx.getBean(RedisStateService.class);
        controlBus = ctx.getBean(ControlBus.class);
        sseHub = ctx.getBean(SseHub.class);
        mapper = ctx.getBean(ObjectMapper.class);
    }

    @AfterAll
    static void tearDownInfra() {
        if (ctx != null) {
            ctx.close();
        }
    }

    private UUID seedExercise() {
        UUID userId = UUID.randomUUID();
        UUID exId = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, 'hash', 'USER')")
            .params(userId, "user-" + userId.toString().substring(0, 8))
            .update();
        jdbc.sql("""
            INSERT INTO exercises (id, user_id, problem_id, problem_title, state)
            VALUES (?, ?, 'cart-total', 'Cart Total', 'ACTIVE')
            """)
            .params(exId, userId)
            .update();
        return exId;
    }

    @Test
    void realPostgresRowLockPreventsSeqCollisionAndAtomicSendAndBatchRollback() throws Exception {
        UUID exId = seedExercise();
        ConversationView conv = store.createConversation(exId, "Real PG");

        // 1. Concurrent appendMessage from 8 threads on same convId -> zero (conversation_id, seq) collisions
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch ready = new CountDownLatch(8);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> seqs = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                final int idx = i;
                seqs.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(3, TimeUnit.SECONDS);
                    return store.appendMessage(conv.id(), "USER", "msg-" + idx, null, null, null, null, null, null).seq();
                }));
            }
            ready.await(3, TimeUnit.SECONDS);
            go.countDown();
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> f : seqs) {
                results.add(f.get(5, TimeUnit.SECONDS));
            }
            assertThat(results).containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8);

            // 2. Concurrent startMainTaskAtomically -> strictly 1 succeeds, 3 fail with CONFLICT
            CountDownLatch sReady = new CountDownLatch(4);
            CountDownLatch sGo = new CountDownLatch(1);
            List<Future<Boolean>> sends = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                sends.add(pool.submit((Callable<Boolean>) () -> {
                    sReady.countDown();
                    sGo.await(3, TimeUnit.SECONDS);
                    try {
                        store.startMainTaskAtomically(exId, conv.id(), "concurrent prompt");
                        return true;
                    } catch (BusinessException bx) {
                        assertThat(bx.errorCode()).isEqualTo(ErrorCode.CONFLICT);
                        return false;
                    }
                }));
            }
            sReady.await(3, TimeUnit.SECONDS);
            sGo.countDown();
            List<Boolean> sendOutcomes = new ArrayList<>();
            for (Future<Boolean> f : sends) {
                sendOutcomes.add(f.get(5, TimeUnit.SECONDS));
            }
            assertThat(sendOutcomes).containsExactlyInAnyOrder(true, false, false, false);

            // 3. Batch rollback test: invalid terminalState violates CHECK constraint -> entire batch rolls back!
            TaskView activeTask = store.findActiveMainTask(conv.id()).orElseThrow();
            int beforeCount = store.listMessages(conv.id()).size();
            assertThatThrownBy(() -> store.commitAssistantTurnBatch(
                conv.id(),
                activeTask.id(),
                "calling tool",
                null,
                null,
                List.of(new ToolCallRecord("tc-rollback", "read_file", "{\"path\":\"A.java\"}")),
                "OPENAI_CHAT",
                List.of(new ToolResultDraft("tc-rollback", "read_file", "ok", null)),
                null,
                null,
                "INVALID_CHECK_STATE",
                null))
                .isInstanceOf(Exception.class);
            assertThat(store.listMessages(conv.id())).hasSize(beforeCount);

            // 4. Successful atomic batch commit + recovery on expired Redis lease
            store.commitAssistantTurnBatch(
                conv.id(),
                activeTask.id(),
                "calling tool",
                null,
                null,
                List.of(new ToolCallRecord("tc-open", "read_file", "{\"path\":\"A.java\"}")),
                "OPENAI_CHAT",
                List.of(),
                null,
                null,
                null,
                null);
            TaskView sub = store.createTask(exId, conv.id(), activeTask.id(), "SUBAGENT", "sub");
            assertThat(store.recoverExpiredMainTask(activeTask.id(), conv.id(), "expired")).isPresent();
            assertThat(store.findTask(activeTask.id()).state()).isEqualTo("INTERRUPTED");
            assertThat(store.findTask(sub.id()).state()).isEqualTo("INTERRUPTED");
            // Calling recoverExpiredSubagentTask after MAIN already recovered is a no-op
            assertThat(store.recoverExpiredSubagentTask(sub.id(), conv.id(), "expired")).isEmpty();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void realRedisPubSubStopInterruptsVirtualThreadAndCommitsCancelledBatchToPostgres() throws Exception {
        UUID exId = seedExercise();
        UUID userId = jdbc.sql("SELECT user_id FROM exercises WHERE id = ?")
            .param(exId).query((rs, r) -> UUID.fromString(rs.getString("user_id"))).single();
        UserSession session = new UserSession(userId, "alice", "USER", "tok");
        ExerciseView ex = new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now());
        ConversationView conv = store.createConversation(exId, "Real PubSub");

        AppProperties props = new AppProperties(
            "http://localhost:5173", "problems", "", true, "admin", "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "key"),
            new AppProperties.Proxy(Duration.ofMinutes(30), "secret"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com", Duration.ofSeconds(10)));

        ExerciseService exercises = mock(ExerciseService.class);
        when(exercises.requireOwned(userId, exId)).thenReturn(ex);
        when(exercises.verifyControl(userId, exId, "ctrl-real")).thenReturn(1L);

        CountDownLatch tool1Entered = new CountDownLatch(1);
        CountDownLatch releaseTool1 = new CountDownLatch(1);
        when(exercises.readFile(userId, exId, "A.java")).thenAnswer(inv -> {
            tool1Entered.countDown();
            try {
                releaseTool1.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return new FileContentView("A.java", "class A {}", "sha-a", 1);
        });

        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        when(modelConfigs.resolveDefaultPersonal(userId)).thenReturn(Optional.of(new ModelTarget(
            UUID.randomUUID(), userId, "PERSONAL", "test", "CUSTOM", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:9999/v1", "gpt-test", "sk-test", 128_000, 4096, false, null, null, 0.0)));

        ModelGateway gateway = mock(ModelGateway.class);
        when(gateway.streamChat(any(), any(), anyString(), any(), anyList(), anyList(), any(), any()))
            .thenReturn(new ChatResult(
                AiMessage.from(
                    ToolExecutionRequest.builder().id("real-1").name("read_file").arguments("{\"path\":\"A.java\"}").build(),
                    ToolExecutionRequest.builder().id("real-2").name("read_file").arguments("{\"path\":\"B.java\"}").build()
                ), 10, 0, 5, 1, 2));

        SkillService skills = mock(SkillService.class);
        when(skills.listEnabledMeta(userId)).thenReturn(List.of());
        CopilotTools tools = new CopilotTools(exercises, skills, HttpClient.newHttpClient(), mapper, props);
        ExecutorService virtualExec = Executors.newVirtualThreadPerTaskExecutor();
        CopilotAgentLoop agent = new CopilotAgentLoop(
            store, tools, exercises, new ProblemCatalog(props, mapper), modelConfigs, gateway,
            skills, redis, sseHub, controlBus, virtualExec, props, ctx.getBean(Clock.class));
        agent.init();

        try {
            TaskView task = agent.send(session, exId, conv.id(), "ctrl-real", "read real files");
            assertThat(tool1Entered.await(3, TimeUnit.SECONDS)).isTrue();
            // Lease must exist in real Redis while running
            assertThat(redis.isTaskLeaseAlive(task.id())).isTrue();

            // Simulate another instance publishing STOP via real Redis Pub/Sub
            ControlBus remoteBus = new ControlBus(redis, mapper);
            remoteBus.send(exId, "STOP", java.util.Map.of("conversationId", conv.id().toString()));
            Thread.sleep(150);
            releaseTool1.countDown();

            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                if ("CANCELLED".equals(store.findTask(task.id()).state())) {
                    break;
                }
                Thread.sleep(20);
            }
            assertThat(store.findTask(task.id()).state()).isEqualTo("CANCELLED");
            assertThat(redis.isTaskLeaseAlive(task.id())).isFalse();
            List<MessageView> msgs = store.listMessages(conv.id());
            assertThat(msgs).extracting(MessageView::role).containsExactly("USER", "ASSISTANT", "TOOL", "TOOL");
            assertThat(msgs.get(3).content()).contains("CANCELLED");
        } finally {
            agent.shutdown();
            virtualExec.shutdownNow();
        }
    }
}
