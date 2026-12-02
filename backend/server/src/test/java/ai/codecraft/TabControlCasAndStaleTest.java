package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ai.codecraft.ai.AiController;
import ai.codecraft.ai.EvaluatorService;
import ai.codecraft.ai.EvaluatorService.ReportView;
import ai.codecraft.ai.InterviewerService;
import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.GlobalExceptionHandler;
import ai.codecraft.copilot.CopilotAgentLoop;
import ai.codecraft.copilot.CopilotController;
import ai.codecraft.copilot.CopilotDtos.BtwMessageView;
import ai.codecraft.copilot.CopilotDtos.ConversationView;
import ai.codecraft.copilot.CopilotStore;
import ai.codecraft.copilot.CopilotTools;
import ai.codecraft.exercise.ExerciseController;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ExerciseStore;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.RedisStateService.ControlLease;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.skill.SkillService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TabControlCasAndStaleTest {
    private static String redisContainerId;
    private static LettuceConnectionFactory redisFactory;
    private static StringRedisTemplate realRedis;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        private MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            now.updateAndGet(cur -> cur.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @BeforeAll
    static void startDockerRedisIfAvailable() {
        try {
            Process start = new ProcessBuilder(
                "docker", "run", "--rm", "-d", "-p", "127.0.0.1::6379", "redis:7.4-alpine")
                .redirectErrorStream(true)
                .start();
            String id = readAll(start).trim();
            if (!start.waitFor(10, TimeUnit.SECONDS) || start.exitValue() != 0 || id.isBlank()) {
                return;
            }
            redisContainerId = id;

            Process portProc = new ProcessBuilder("docker", "port", id, "6379/tcp")
                .redirectErrorStream(true)
                .start();
            String mapping = readAll(portProc).trim();
            if (!portProc.waitFor(5, TimeUnit.SECONDS) || portProc.exitValue() != 0 || !mapping.contains(":")) {
                stopDockerRedis();
                return;
            }
            int port = Integer.parseInt(mapping.substring(mapping.lastIndexOf(':') + 1).trim());

            LettuceConnectionFactory factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port));
            factory.afterPropertiesSet();
            StringRedisTemplate tpl = new StringRedisTemplate(factory);
            tpl.afterPropertiesSet();

            long deadline = System.currentTimeMillis() + 5000;
            boolean ready = false;
            while (System.currentTimeMillis() < deadline) {
                try {
                    String pong = tpl.getConnectionFactory().getConnection().ping();
                    if ("PONG".equalsIgnoreCase(pong)) {
                        ready = true;
                        break;
                    }
                } catch (Exception ignored) {
                    Thread.sleep(100);
                }
            }
            if (ready) {
                redisFactory = factory;
                realRedis = tpl;
            } else {
                factory.destroy();
                stopDockerRedis();
            }
        } catch (Exception ignored) {
            stopDockerRedis();
        }
    }

    @AfterAll
    static void stopDockerRedis() {
        if (redisFactory != null) {
            redisFactory.destroy();
            redisFactory = null;
        }
        if (redisContainerId != null) {
            try {
                new ProcessBuilder("docker", "rm", "-f", redisContainerId)
                    .redirectErrorStream(true)
                    .start()
                    .waitFor(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // ignore cleanup failure
            }
            redisContainerId = null;
        }
    }

    private static String readAll(Process p) throws Exception {
        try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(line);
            }
            return sb.toString();
        }
    }

    @Test
    void realRedisSessionLoginSlidingRenewalExpiryAndLogout() {
        Assumptions.assumeTrue(realRedis != null, "Docker Redis not available");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        RedisStateService svc = new RedisStateService(realRedis, clock);

        String tokenHash = "sess-" + UUID.randomUUID();
        svc.saveSession(tokenHash, UUID.randomUUID().toString(), "alice", "USER");

        Optional<Map<Object, Object>> found = svc.getSession(tokenHash);
        assertThat(found).isPresent();
        assertThat(found.get().get("username")).isEqualTo("alice");

        // Advance 23 hours: still valid, and getSession slides expiry by another 24h
        clock.advance(Duration.ofHours(23));
        assertThat(svc.getSession(tokenHash)).isPresent();

        // Advance another 23 hours (total 46h from start, 23h from last access): still valid
        clock.advance(Duration.ofHours(23));
        assertThat(svc.getSession(tokenHash)).isPresent();

        // Advance 25 hours without access: expired cleanly
        clock.advance(Duration.ofHours(25));
        assertThat(svc.getSession(tokenHash)).isEmpty();

        // Logout immediately deletes active session
        String tokenHash2 = "sess-" + UUID.randomUUID();
        svc.saveSession(tokenHash2, UUID.randomUUID().toString(), "bob", "USER");
        assertThat(svc.getSession(tokenHash2)).isPresent();
        svc.deleteSession(tokenHash2);
        assertThat(svc.getSession(tokenHash2)).isEmpty();
    }

    @Test
    void realRedisConcurrentTakeoverCasAllowsOnlyOneWinner() throws Exception {
        Assumptions.assumeTrue(realRedis != null, "Docker Redis not available");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        RedisStateService svc = new RedisStateService(realRedis, clock);

        UUID exerciseId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // Tab A acquires gen 1; Tab B..I observe HELD at gen 1
        ControlLease tabA = svc.acquireControl(exerciseId, userId, null);
        assertThat(tabA.status()).isEqualTo("ACQUIRED");
        assertThat(tabA.generation()).isEqualTo(1L);

        ControlLease observer = svc.acquireControl(exerciseId, userId, null);
        assertThat(observer.status()).isEqualTo("HELD");
        assertThat(observer.generation()).isEqualTo(1L);

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<ControlLease> winners = new ArrayList<>();
        List<ErrorCode> conflicts = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        ControlLease won = svc.takeoverControl(exerciseId, userId, 1L);
                        synchronized (winners) {
                            winners.add(won);
                        }
                    } catch (BusinessException ex) {
                        synchronized (conflicts) {
                            conflicts.add(ex.errorCode());
                        }
                    }
                    return null;
                }));
            }
            ready.await(5, TimeUnit.SECONDS);
            go.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(winners).hasSize(1);
        assertThat(winners.getFirst().status()).isEqualTo("ACQUIRED");
        assertThat(winners.getFirst().generation()).isEqualTo(2L);
        assertThat(conflicts).hasSize(threads - 1).containsOnly(ErrorCode.CONTROL_HELD);

        // Old Tab A token must now fail with STALE_CONTROL
        assertThatThrownBy(() -> svc.verifyControl(exerciseId, userId, tabA.token()))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.STALE_CONTROL);

        // Winner token succeeds and returns generation 2
        assertThat(svc.verifyControl(exerciseId, userId, winners.getFirst().token())).isEqualTo(2L);
    }

    @Test
    void realRedisVerifyControlAtomicallyRenewsTtlAndExpiresWithClock() {
        Assumptions.assumeTrue(realRedis != null, "Docker Redis not available");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        RedisStateService svc = new RedisStateService(realRedis, clock);

        UUID exerciseId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        ControlLease lease = svc.acquireControl(exerciseId, userId, null);

        // Advance 11h (< 12h TTL): verifyControl succeeds AND atomically renews for another 12h
        clock.advance(Duration.ofHours(11));
        assertThat(svc.verifyControl(exerciseId, userId, lease.token())).isEqualTo(1L);
        Long ttlSeconds = realRedis.getExpire("cc:ctrl:" + exerciseId, TimeUnit.SECONDS);
        assertThat(ttlSeconds).isNotNull().isGreaterThan(11 * 3600L);

        // Advance 11h again (22h total, 11h since last verify): still valid because verifyControl renewed TTL
        clock.advance(Duration.ofHours(11));
        assertThat(svc.verifyControl(exerciseId, userId, lease.token())).isEqualTo(1L);

        // Advance 13h without verifyControl: expired -> STALE_CONTROL
        clock.advance(Duration.ofHours(13));
        assertThatThrownBy(() -> svc.verifyControl(exerciseId, userId, lease.token()))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.STALE_CONTROL);
    }

    @Test
    @SuppressWarnings("unchecked")
    void authServiceSessionLifecycleAndClockExpiryWithInMemoryRedisStub() {
        Map<String, Map<Object, Object>> hashes = new ConcurrentHashMap<>();
        StringRedisTemplate stubTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(stubTemplate.opsForHash()).thenReturn(hashOps);
        doAnswer(inv -> {
            hashes.computeIfAbsent(inv.getArgument(0), k -> new ConcurrentHashMap<>())
                .putAll(inv.getArgument(1));
            return null;
        }).when(hashOps).putAll(anyString(), any());
        doAnswer(inv -> {
            hashes.computeIfAbsent(inv.getArgument(0), k -> new ConcurrentHashMap<>())
                .put(inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(hashOps).put(anyString(), any(), any());
        when(hashOps.entries(anyString())).thenAnswer(inv ->
            new HashMap<>(hashes.getOrDefault(inv.getArgument(0), Map.of())));
        when(stubTemplate.delete(anyString())).thenAnswer(inv ->
            hashes.remove(inv.<String>getArgument(0)) != null);

        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        RedisStateService redis = new RedisStateService(stubTemplate, clock);
        AuthService auth = new AuthService(mock(JdbcClient.class), redis, new AppProperties(
            "http://localhost:5173", "problems", "", true, "admin", "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "key"),
            new AppProperties.Proxy(Duration.ofMinutes(30), "secret"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com", Duration.ofSeconds(10))));

        // Simulate login saving session hash
        UUID userId = UUID.randomUUID();
        String rawToken = "raw-session-token";
        String tokenHash = ai.codecraft.auth.PasswordHasher.sha256Hex(rawToken);
        redis.saveSession(tokenHash, userId.toString(), "carol", "USER");

        Optional<UserSession> s1 = auth.authenticate(rawToken);
        assertThat(s1).isPresent();
        assertThat(s1.get().userId()).isEqualTo(userId);

        // Advance 25h without access -> expires deterministically via Clock
        clock.advance(Duration.ofHours(25));
        assertThat(auth.authenticate(rawToken)).isEmpty();

        // New login + explicit logout clears session
        redis.saveSession(tokenHash, userId.toString(), "carol", "USER");
        UserSession active = auth.authenticate(rawToken).orElseThrow();
        auth.logout(active);
        assertThat(auth.authenticate(rawToken)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void allNewlyProtectedWriteEndpointsEnforceXControlTokenAndTakeoverConflictViaMockMvc() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UUID convId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "hash-alice");

        RedisStateService redis = mock(RedisStateService.class);
        when(redis.verifyControl(eq(exerciseId), eq(userId), eq("valid-tok"))).thenReturn(2L);
        when(redis.verifyControl(eq(exerciseId), eq(userId), eq("stale-tok")))
            .thenThrow(new BusinessException(ErrorCode.STALE_CONTROL, "stale control"));
        when(redis.verifyControl(eq(exerciseId), eq(userId), eq(null)))
            .thenThrow(new BusinessException(ErrorCode.STALE_CONTROL, "missing control"));
        when(redis.takeoverControl(eq(exerciseId), eq(userId), eq(1L)))
            .thenThrow(new BusinessException(ErrorCode.CONTROL_HELD, "generation conflict"));

        ExerciseView activeEx = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1L,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now());
        ExerciseView endedEx = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1L,
            2700, Instant.now(), Instant.now(), null, "AUTO", Instant.now(), Instant.now());

        JdbcClient jdbc = mock(JdbcClient.class, Answers.RETURNS_DEEP_STUBS);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        SseHub sseHub = mock(SseHub.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ProxyTokenService proxyTokens = mock(ProxyTokenService.class);
        ObjectMapper mapper = new ObjectMapper();
        ExecutorService direct = Executors.newVirtualThreadPerTaskExecutor();

        AppProperties props = new AppProperties(
            "http://localhost:5173", "problems", "", true, "admin", "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "key"),
            new AppProperties.Proxy(Duration.ofMinutes(30), "secret"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com", Duration.ofSeconds(10)));

        ExerciseStore exerciseStore = mock(ExerciseStore.class);
        ExerciseService exerciseService = spy(new ExerciseService(
            jdbc, problems, sandbox, redis, sseHub, mock(ControlBus.class), modelConfigs, proxyTokens,
            direct, mapper, props, exerciseStore));
        AtomicReference<ExerciseView> currentEx = new AtomicReference<>(activeEx);
        doAnswer(inv -> currentEx.get()).when(exerciseService).requireOwned(userId, exerciseId);
        when(exerciseStore.markEndedAndQueueReport(userId, exerciseId))
            .thenReturn(new ExerciseStore.TransitionResult(endedEx, true));
        when(exerciseStore.updateSettings(eq(userId), eq(exerciseId), any()))
            .thenReturn(activeEx);
        when(exerciseStore.deleteOwned(userId, exerciseId)).thenReturn(activeEx);

        CopilotStore copilotStore = mock(CopilotStore.class);
        when(copilotStore.createConversation(exerciseId, "Chat 2"))
            .thenReturn(new ConversationView(convId, exerciseId, "Chat 2", null, 0, Instant.now(), Instant.now()));
        when(copilotStore.requireConversation(exerciseId, convId))
            .thenReturn(new ConversationView(convId, exerciseId, "Chat 1", null, 0, Instant.now(), Instant.now()));
        when(copilotStore.appendBtw(eq(exerciseId), eq(convId), eq("USER"), anyString(), eq(null)))
            .thenReturn(new BtwMessageView(UUID.randomUUID(), convId, "USER", "hi", null, Instant.now()));
        ModelTarget target = new ModelTarget(
            UUID.randomUUID(), userId, "PERSONAL", "Test", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4o", "sk-test", 128000, 4096, false, null, null, 0.2);
        when(modelConfigs.resolveDefaultPersonal(userId)).thenReturn(Optional.of(target));
        when(modelConfigs.resolvePlatformRole("INTERVIEWER")).thenReturn(target);

        CopilotAgentLoop agentLoop = new CopilotAgentLoop(
            copilotStore, mock(CopilotTools.class), exerciseService, problems,
            modelConfigs, mock(ModelGateway.class), mock(SkillService.class),
            redis, sseHub, mock(ControlBus.class), direct, props, Clock.systemUTC());

        InterviewerService interviewer = new InterviewerService(
            jdbc, exerciseService, problems, modelConfigs, mock(ModelGateway.class), redis, sseHub, direct);

        EvaluatorService evaluator = new EvaluatorService(
            jdbc, exerciseService, problems, modelConfigs, mock(ModelGateway.class), redis, sseHub, direct, mapper);
        when(jdbc.sql(contains("FROM evaluation_reports"))
                .param(exerciseId)
                .query(any(RowMapper.class))
                .optional())
            .thenReturn(Optional.of(new ReportView(exerciseId, "QUEUED", null, "", "{}", null, Instant.now())));
        when(jdbc.sql(contains("INSERT INTO evaluation_reports"))
                .param(exerciseId)
                .update())
            .thenReturn(1);

        MockMvc mvc = MockMvcBuilders
            .standaloneSetup(
                new ExerciseController(problems, exerciseService, sseHub),
                new CopilotController(agentLoop),
                new AiController(interviewer, evaluator))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

        // 0. Takeover CAS conflict returns 409 CONTROL_HELD
        mvc.perform(post("/api/exercises/" + exerciseId + "/control/takeover")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedGeneration\":1}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CONTROL_HELD"));

        // 1. PUT /api/exercises/{id}/settings
        mvc.perform(put("/api/exercises/" + exerciseId + "/settings")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"approvalMode\":\"ASK\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(put("/api/exercises/" + exerciseId + "/settings")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "stale-tok")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"approvalMode\":\"ASK\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(put("/api/exercises/" + exerciseId + "/settings")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"approvalMode\":\"ASK\"}"))
            .andExpect(status().isOk());

        // 2. POST /api/exercises/{id}/copilot/conversations
        mvc.perform(post("/api/exercises/" + exerciseId + "/copilot/conversations")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Chat 2\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(post("/api/exercises/" + exerciseId + "/copilot/conversations")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Chat 2\"}"))
            .andExpect(status().isOk());

        // 3. POST /api/exercises/{id}/copilot/conversations/{convId}/btw
        mvc.perform(post("/api/exercises/" + exerciseId + "/copilot/conversations/" + convId + "/btw")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "stale-tok")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"prompt\":\"why?\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(post("/api/exercises/" + exerciseId + "/copilot/conversations/" + convId + "/btw")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"prompt\":\"why?\"}"))
            .andExpect(status().isOk());

        // 4. POST /api/exercises/{id}/interviewer/messages
        mvc.perform(post("/api/exercises/" + exerciseId + "/interviewer/messages")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"mode\":\"CLARIFY\",\"content\":\"edge cases?\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(post("/api/exercises/" + exerciseId + "/interviewer/messages")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"mode\":\"CLARIFY\",\"content\":\"edge cases?\"}"))
            .andExpect(status().isOk());

        // 5. POST /api/exercises/{id}/end preserves control so retryReport works for holder & rejects stale
        mvc.perform(post("/api/exercises/" + exerciseId + "/end")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok"))
            .andExpect(status().isOk());
        verify(redis, never()).releaseControl(exerciseId);

        currentEx.set(endedEx);
        mvc.perform(post("/api/exercises/" + exerciseId + "/report/retry")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "stale-tok"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(post("/api/exercises/" + exerciseId + "/report/retry")
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok"))
            .andExpect(status().isOk());

        // 6. DELETE /api/exercises/{id}
        mvc.perform(delete("/api/exercises/" + exerciseId)
                .requestAttr(AuthInterceptor.SESSION_ATTR, user))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("STALE_CONTROL"));
        mvc.perform(delete("/api/exercises/" + exerciseId)
                .requestAttr(AuthInterceptor.SESSION_ATTR, user)
                .header("X-Control-Token", "valid-tok"))
            .andExpect(status().isOk());
        verify(redis).releaseControl(exerciseId);
    }
}
