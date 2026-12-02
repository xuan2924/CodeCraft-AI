package ai.codecraft;

import ai.codecraft.ai.EvaluatorService;
import ai.codecraft.ai.InterviewerService;
import ai.codecraft.ai.InterviewerService.InterviewerMessageView;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.StreamCallbacks;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvaluatorAndInterviewerBoundsTest {

    @Test
    @SuppressWarnings("unchecked")
    void ensureReportStreamGroupUsesZeroOffsetAndClaimPendingDecodesXautoclaim() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(template.opsForStream()).thenReturn(streamOps);

        RedisStateService redis = new RedisStateService(template);
        redis.ensureReportStreamGroup();

        verify(streamOps).createGroup(
            RedisStateService.REPORT_STREAM,
            ReadOffset.from("0-0"),
            RedisStateService.REPORT_GROUP
        );

        when(template.execute(
            any(DefaultRedisScript.class),
            eq(List.of(RedisStateService.REPORT_STREAM)),
            eq(RedisStateService.REPORT_GROUP),
            eq("eval-recover"),
            eq("60000"),
            eq("4")
        )).thenReturn(List.of(
            "1700000000001-0",
            "4",
            "exerciseId",
            "11111111-1111-1111-1111-111111111111",
            "userId",
            "22222222-2222-2222-2222-222222222222"
        ));

        List<MapRecord<String, Object, Object>> claimed =
            redis.claimPendingReports("eval-recover", Duration.ofSeconds(60), 4);
        assertThat(claimed).hasSize(1);
        assertThat(claimed.getFirst().getId().getValue()).isEqualTo("1700000000001-0");
        assertThat(claimed.getFirst().getValue())
            .containsEntry("exerciseId", "11111111-1111-1111-1111-111111111111")
            .containsEntry("userId", "22222222-2222-2222-2222-222222222222");
    }

    @Test
    void evaluatorReclaimsPelCrashOnceGroupInitAndGuardsDuplicateGeneration() {
        InMemoryDb db = new InMemoryDb();
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        db.seedReportRow(exerciseId, "QUEUED");

        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);

        ExerciseView ex = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1,
            2700, Instant.now().minusSeconds(60), Instant.now(), null, "AUTO", Instant.now(), Instant.now());
        when(exercises.requireById(exerciseId)).thenReturn(ex);
        when(exercises.requireOwned(userId, exerciseId)).thenReturn(ex);
        when(exercises.listTestRuns(exerciseId, 20)).thenReturn(List.of());
        when(exercises.listFiles(userId, exerciseId)).thenReturn(new FileTreeView(1L, List.of(), Map.of(), List.of("src/main/java")));
        when(problems.require("cart-total")).thenReturn(new ProblemCatalog.ProblemDefinition(
            new ProblemCatalog.ProblemSummary("cart-total", "Cart", "Desc", "EASY", "java", 2700,
                List.of("src/main/java"), 8, 12),
            "Base", "Chal", 30));
        when(modelConfigs.resolvePlatformRole("EVALUATOR")).thenReturn(new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Platform Evaluator", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4.1", "sk-eval", 128000, 4096, false, null, null, 0.1));
        when(gateway.streamChat(eq(userId), eq(exerciseId), eq("EVALUATOR"), any(), any(), any(), any(), any()))
            .thenReturn(new ChatResult(AiMessage.from("Evaluation OK"), 10, 0, 10, 5L, 20L));

        MapRecord<String, Object, Object> pelRecord = StreamRecords.newRecord()
            .in(RedisStateService.REPORT_STREAM)
            .withId(RecordId.of("1700000000001-0"))
            .ofMap(Map.<Object, Object>of("exerciseId", exerciseId.toString(), "userId", userId.toString()));
        MapRecord<String, Object, Object> duplicateRecord = StreamRecords.newRecord()
            .in(RedisStateService.REPORT_STREAM)
            .withId(RecordId.of("1700000000002-0"))
            .ofMap(Map.<Object, Object>of("exerciseId", exerciseId.toString(), "userId", userId.toString()));

        when(redis.claimPendingReports(anyString(), any(), anyInt()))
            .thenReturn(List.of(pelRecord))
            .thenReturn(List.of());
        when(redis.readReportBatch(anyString(), any()))
            .thenReturn(List.of())
            .thenReturn(List.of(duplicateRecord));

        EvaluatorService evaluator = new EvaluatorService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub,
            directExecutor(), new ObjectMapper());

        // Poll 1: creates group once, claims stale PEL record from crashed consumer, generates report, ACKs
        evaluator.pollOnce(Duration.ofMillis(10), Duration.ofSeconds(60));
        // Poll 2: does NOT call ensureReportStreamGroup again; duplicate stream delivery is skipped by WHERE state='QUEUED'
        evaluator.pollOnce(Duration.ofMillis(10), Duration.ofSeconds(60));

        verify(redis, times(1)).ensureReportStreamGroup();
        verify(redis).ackReport("1700000000001-0");
        verify(redis).ackReport("1700000000002-0");
        verify(gateway, times(1)).streamChat(eq(userId), eq(exerciseId), eq("EVALUATOR"), any(), any(), any(), any(), any());
        assertThat(evaluator.getReport(new UserSession(userId, "u", "USER", "t"), exerciseId).orElseThrow().state())
            .isEqualTo("READY");
    }

    @Test
    void retryReportRejectsQueuedOrRunningConcurrentlyAndEnforcesRateLimit() throws Exception {
        InMemoryDb db = new InMemoryDb();
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "tok");

        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);

        ExerciseView ended = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1,
            2700, Instant.now().minusSeconds(60), Instant.now(), null, "AUTO", Instant.now(), Instant.now());
        when(exercises.requireOwned(userId, exerciseId)).thenReturn(ended);

        EvaluatorService evaluator = new EvaluatorService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub,
            directExecutor(), new ObjectMapper());

        // 1. Existing QUEUED or RUNNING report must be rejected with CONFLICT and never enqueued
        db.seedReportRow(exerciseId, "QUEUED");
        assertThatThrownBy(() -> evaluator.retryReport(user, exerciseId, "ctrl-1"))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.CONFLICT);

        db.seedReportRow(exerciseId, "RUNNING");
        assertThatThrownBy(() -> evaluator.retryReport(user, exerciseId, "ctrl-1"))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.CONFLICT);
        verify(redis, never()).enqueueReport(any(), any());

        // 2. FAILED report allows exactly one concurrent retry winner
        db.seedReportRow(exerciseId, "FAILED");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger successes = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Runnable task = () -> {
                ready.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                    evaluator.retryReport(user, exerciseId, "ctrl-1");
                    successes.incrementAndGet();
                } catch (BusinessException ex) {
                    if (ex.errorCode() == ErrorCode.CONFLICT) {
                        conflicts.incrementAndGet();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            };
            Future<?> f1 = pool.submit(task);
            Future<?> f2 = pool.submit(task);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        }
        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        verify(redis, times(1)).enqueueReport(exerciseId, userId);

        // 3. Rate limiter rejection blocks retryReport before DB/enqueue
        db.seedReportRow(exerciseId, "FAILED");
        doThrow(new BusinessException(ErrorCode.RATE_LIMITED, "Rate limit exceeded"))
            .when(redis).checkRateLimit(eq("report-retry"), eq(userId.toString()), anyInt(), anyDouble());
        assertThatThrownBy(() -> evaluator.retryReport(user, exerciseId, "ctrl-1"))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.RATE_LIMITED);
        verify(redis, times(1)).enqueueReport(exerciseId, userId);
    }

    @Test
    void stopWorkerInterruptsBlockedWorkerThreadPromptly() throws Exception {
        InMemoryDb db = new InMemoryDb();
        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);

        CountDownLatch enteredRead = new CountDownLatch(1);
        CountDownLatch exitedRead = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        when(redis.claimPendingReports(anyString(), any(), anyInt())).thenReturn(List.of());
        when(redis.readReportBatch(anyString(), any())).thenAnswer(inv -> {
            enteredRead.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException ie) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                exitedRead.countDown();
            }
            return List.of();
        });

        try (ExecutorService virtualExec = Executors.newVirtualThreadPerTaskExecutor()) {
            EvaluatorService evaluator = new EvaluatorService(
                db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub,
                virtualExec, new ObjectMapper());
            evaluator.startWorker();
            assertThat(enteredRead.await(3, TimeUnit.SECONDS)).isTrue();

            evaluator.stopWorker();
            assertThat(exitedRead.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(interrupted.get()).isTrue();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void evaluatorAndInterviewerSanitizeInternalExceptionsWithoutLeakingRawMessages() {
        InMemoryDb db = new InMemoryDb();
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "bob", "USER", "tok");
        db.seedReportRow(exerciseId, "QUEUED");

        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);

        ExerciseView ex = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1,
            2700, Instant.now().minusSeconds(60), Instant.now(), null, "AUTO", Instant.now(), Instant.now());
        when(exercises.requireById(exerciseId)).thenReturn(ex);
        when(exercises.requireOwned(userId, exerciseId)).thenReturn(ex);
        when(exercises.listTestRuns(exerciseId, 20)).thenReturn(List.of());
        when(exercises.listTestRuns(exerciseId, 3)).thenReturn(List.of());
        when(exercises.listFiles(userId, exerciseId)).thenReturn(new FileTreeView(1L, List.of(), Map.of(), List.of("src/main/java")));
        when(problems.require("cart-total")).thenReturn(new ProblemCatalog.ProblemDefinition(
            new ProblemCatalog.ProblemSummary("cart-total", "Cart", "Desc", "EASY", "java", 2700,
                List.of("src/main/java"), 8, 12),
            "Base", "Chal", 30));
        when(modelConfigs.resolvePlatformRole("EVALUATOR")).thenReturn(new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Eval", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4.1", "sk-eval", 128000, 4096, false, null, null, 0.1));
        when(modelConfigs.resolvePlatformRole("INTERVIEWER")).thenReturn(new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Interviewer", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4.1", "sk-int", 128000, 4096, false, null, null, 0.1));

        when(gateway.streamChat(eq(userId), eq(exerciseId), anyString(), any(), any(), any(), any(), any()))
            .thenThrow(new RuntimeException("jdbc:postgresql://secret-db:5432/prod password=leaked"));

        EvaluatorService evaluator = new EvaluatorService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub,
            directExecutor(), new ObjectMapper());
        evaluator.generateReport(exerciseId, userId);

        var failed = evaluator.getReport(user, exerciseId).orElseThrow();
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.errorMessage()).isEqualTo("Report generation failed");
        assertThat(failed.errorMessage()).doesNotContain("secret-db").doesNotContain("leaked");

        ArgumentCaptor<Map<String, Object>> sseCaptor = ArgumentCaptor.forClass(Map.class);
        verify(sseHub, times(2)).broadcast(eq(exerciseId), eq("report_state"), sseCaptor.capture());
        assertThat(sseCaptor.getAllValues().getLast().get("error")).isEqualTo("Report generation failed");

        InterviewerService interviewer = new InterviewerService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub, directExecutor());
        interviewer.ask(user, exerciseId, "ctrl-1", "CLARIFY", null, "Can quantity be 0?");

        verify(sseHub).broadcast(eq(exerciseId), eq("interviewer_error"), sseCaptor.capture());
        assertThat(sseCaptor.getValue().get("error")).isEqualTo("Interviewer failed");
    }

    @Test
    void interviewerListInternalReturnsLatest80InChronologicalOrderAndEnforcesCharBudget() {
        InMemoryDb db = new InMemoryDb();
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "carol", "USER", "tok");

        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);
        when(exercises.requireOwned(userId, exerciseId)).thenReturn(new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now()));

        // Seed 95 short messages -> latest 80 (msg-016..msg-095) returned in ascending chronological order
        for (int i = 1; i <= 95; i++) {
            db.seedMessage(exerciseId, "CLARIFY", null, i % 2 == 0 ? "ASSISTANT" : "USER", String.format("msg-%03d", i));
        }

        InterviewerService interviewer = new InterviewerService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub, directExecutor());

        List<InterviewerMessageView> latest80 = interviewer.listMessages(user, exerciseId);
        assertThat(latest80).hasSize(80);
        assertThat(latest80.getFirst().content()).isEqualTo("msg-016");
        assertThat(latest80.getLast().content()).isEqualTo("msg-095");

        // Now add oversized messages exceeding MAX_HISTORY_CHARS -> keeps newest within budget in ascending order
        UUID exBudget = UUID.randomUUID();
        when(exercises.requireOwned(userId, exBudget)).thenReturn(new ExerciseView(
            exBudget, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now()));
        String chunk = "x".repeat(12_000);
        for (int i = 1; i <= 6; i++) {
            db.seedMessage(exBudget, "CLARIFY", null, "USER", "turn-" + i + ":" + chunk);
        }
        List<InterviewerMessageView> budgeted = interviewer.listMessages(user, exBudget);
        int totalChars = budgeted.stream().mapToInt(m -> m.content().length()).sum();
        assertThat(totalChars).isLessThanOrEqualTo(InterviewerService.MAX_HISTORY_CHARS);
        assertThat(budgeted).isNotEmpty();
        assertThat(budgeted.getLast().content()).startsWith("turn-6:");
        assertThat(budgeted.getFirst().content()).doesNotStartWith("turn-1:");
    }

    @Test
    void streamingAccumulationIsBoundedInEvaluatorAndInterviewer() {
        InMemoryDb db = new InMemoryDb();
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "dave", "USER", "tok");
        db.seedReportRow(exerciseId, "QUEUED");

        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);

        ExerciseView ex = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1,
            2700, Instant.now().minusSeconds(60), Instant.now(), null, "AUTO", Instant.now(), Instant.now());
        when(exercises.requireById(exerciseId)).thenReturn(ex);
        when(exercises.requireOwned(userId, exerciseId)).thenReturn(ex);
        when(exercises.listTestRuns(exerciseId, 20)).thenReturn(List.of());
        when(exercises.listTestRuns(exerciseId, 3)).thenReturn(List.of());
        when(exercises.listFiles(userId, exerciseId)).thenReturn(new FileTreeView(1L, List.of(), Map.of(), List.of("src/main/java")));
        when(problems.require("cart-total")).thenReturn(new ProblemCatalog.ProblemDefinition(
            new ProblemCatalog.ProblemSummary("cart-total", "Cart", "Desc", "EASY", "java", 2700,
                List.of("src/main/java"), 8, 12),
            "Base", "Chal", 30));
        when(modelConfigs.resolvePlatformRole("EVALUATOR")).thenReturn(new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Eval", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4.1", "sk-eval", 128000, 4096, false, null, null, 0.1));
        when(modelConfigs.resolvePlatformRole("INTERVIEWER")).thenReturn(new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Interviewer", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4.1", "sk-int", 128000, 4096, false, null, null, 0.1));

        String bigChunk = "A".repeat(70_000);
        when(gateway.streamChat(eq(userId), eq(exerciseId), anyString(), any(), any(), any(), any(), any()))
            .thenAnswer(inv -> {
                StreamCallbacks cb = inv.getArgument(7);
                cb.onTextDelta().accept(bigChunk);
                cb.onTextDelta().accept(bigChunk);
                cb.onTextDelta().accept(bigChunk);
                return new ChatResult(null, 10, 0, 10, 5L, 20L);
            });

        EvaluatorService evaluator = new EvaluatorService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub,
            directExecutor(), new ObjectMapper());
        evaluator.generateReport(exerciseId, userId);
        String savedReport = evaluator.getReport(user, exerciseId).orElseThrow().contentMarkdown();
        int bodyLen = savedReport.substring(savedReport.indexOf("---\n\n") + 5).length();
        assertThat(bodyLen).isEqualTo(EvaluatorService.MAX_STREAM_CHARS);

        InterviewerService interviewer = new InterviewerService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub, directExecutor());
        interviewer.ask(user, exerciseId, "ctrl-1", "CLARIFY", null, "Explain");
        List<InterviewerMessageView> msgs = interviewer.listMessages(user, exerciseId);
        assertThat(msgs.getLast().role()).isEqualTo("ASSISTANT");
        assertThat(msgs.getLast().content().length()).isEqualTo(InterviewerService.MAX_STREAM_CHARS);
    }

    @Test
    void reportClaimReclaimsStaleRunningButSkipsFreshRunning() {
        InMemoryDb db = new InMemoryDb();
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UUID freshExerciseId = UUID.randomUUID();
        db.seedReportRow(exerciseId, "RUNNING", Instant.now().minus(11, ChronoUnit.MINUTES));
        db.seedReportRow(freshExerciseId, "RUNNING", Instant.now());

        ExerciseService exercises = mock(ExerciseService.class);
        ProblemCatalog problems = mock(ProblemCatalog.class);
        ModelConfigService modelConfigs = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        RedisStateService redis = mock(RedisStateService.class);
        SseHub sseHub = mock(SseHub.class);

        ExerciseView ex = new ExerciseView(
            exerciseId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1,
            2700, Instant.now().minusSeconds(60), Instant.now(), null, "AUTO", Instant.now(), Instant.now());
        when(exercises.requireOwned(userId, exerciseId)).thenReturn(ex);
        when(exercises.requireById(exerciseId)).thenReturn(ex);
        when(exercises.listTestRuns(exerciseId, 20)).thenReturn(List.of());
        when(exercises.listFiles(userId, exerciseId))
            .thenReturn(new FileTreeView(1L, List.of(), Map.of(), List.of("src/main/java")));
        when(problems.require("cart-total")).thenReturn(new ProblemCatalog.ProblemDefinition(
            new ProblemCatalog.ProblemSummary("cart-total", "Cart", "Desc", "EASY", "java", 2700,
                List.of("src/main/java"), 8, 12),
            "Base", "Chal", 30));
        when(modelConfigs.resolvePlatformRole("EVALUATOR")).thenReturn(new ModelTarget(
            UUID.randomUUID(), null, "PLATFORM", "Eval", "OPENAI", ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1", "gpt-4.1", "sk-eval", 128000, 4096, false, null, null, 0.1));
        when(gateway.streamChat(eq(userId), eq(exerciseId), eq("EVALUATOR"), any(), any(), any(), any(), any()))
            .thenReturn(new ChatResult(AiMessage.from("report"), 10, 0, 5, 1L, 2L));

        EvaluatorService evaluator = new EvaluatorService(
            db.jdbcClient(), exercises, problems, modelConfigs, gateway, redis, sseHub,
            directExecutor(), new ObjectMapper());

        // A stale RUNNING row left by a crashed worker is reclaimed and completed.
        evaluator.generateReport(exerciseId, userId);
        UserSession user = new UserSession(userId, "erin", "USER", "tok");
        assertThat(evaluator.getReport(user, exerciseId).orElseThrow().state()).isEqualTo("READY");
        verify(gateway).streamChat(eq(userId), eq(exerciseId), eq("EVALUATOR"), any(), any(), any(), any(), any());

        // A fresh RUNNING row belongs to another live worker and must not be stolen.
        evaluator.generateReport(freshExerciseId, userId);
        assertThat(db.reportState(freshExerciseId)).isEqualTo("RUNNING");
        verify(gateway, times(1)).streamChat(any(), any(), any(), any(), any(), any(), any(), any());
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override public void shutdown() { shutdown = true; }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    private static final class InMemoryDb {
        private record InterviewerRow(
            UUID id, UUID exerciseId, String mode, Integer hintLevel, String role, String content, Instant createdAt
        ) {}

        private static final class ReportRow {
            final UUID exerciseId;
            String state = "QUEUED";
            String modelName;
            String contentMarkdown = "";
            String summaryJson = "{}";
            String errorMessage;
            Instant updatedAt = Instant.now();

            ReportRow(UUID exerciseId, String state) {
                this.exerciseId = exerciseId;
                this.state = state;
            }
        }

        private final Map<UUID, ReportRow> reports = new HashMap<>();
        private final List<InterviewerRow> messages = new ArrayList<>();

        synchronized void seedReportRow(UUID exerciseId, String state) {
            reports.put(exerciseId, new ReportRow(exerciseId, state));
        }

        synchronized void seedReportRow(UUID exerciseId, String state, Instant updatedAt) {
            ReportRow row = new ReportRow(exerciseId, state);
            row.updatedAt = updatedAt;
            reports.put(exerciseId, row);
        }

        synchronized String reportState(UUID exerciseId) {
            ReportRow row = reports.get(exerciseId);
            return row == null ? null : row.state;
        }

        synchronized void seedMessage(UUID exerciseId, String mode, Integer hintLevel, String role, String content) {
            messages.add(new InterviewerRow(
                UUID.randomUUID(), exerciseId, mode, hintLevel, role, content,
                Instant.now().plusNanos(messages.size())));
        }

        JdbcClient jdbcClient() {
            return (JdbcClient) Proxy.newProxyInstance(
                JdbcClient.class.getClassLoader(),
                new Class<?>[]{JdbcClient.class},
                (proxy, method, args) -> {
                    if ("sql".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String sql) {
                        return statementSpec(sql, new ArrayList<>());
                    }
                    throw new UnsupportedOperationException("Unsupported JdbcClient method: " + method.getName());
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
                            yield mappedQuerySpec(executeQueryRows(sql, params, mapper));
                        }
                        throw new UnsupportedOperationException("Unsupported query overload");
                    }
                    default -> throw new UnsupportedOperationException("Unsupported StatementSpec method: " + method.getName());
                });
        }

        private JdbcClient.MappedQuerySpec<?> mappedQuerySpec(List<?> rows) {
            return (JdbcClient.MappedQuerySpec<?>) Proxy.newProxyInstance(
                JdbcClient.MappedQuerySpec.class.getClassLoader(),
                new Class<?>[]{JdbcClient.MappedQuerySpec.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "list" -> rows;
                    case "optional" -> rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
                    case "single" -> {
                        if (rows.size() != 1) {
                            throw new IllegalStateException("Expected 1 row, got " + rows.size());
                        }
                        yield rows.getFirst();
                    }
                    default -> throw new UnsupportedOperationException("Unsupported MappedQuerySpec method: " + method.getName());
                });
        }

        private synchronized int executeUpdate(String sql, List<Object> params) {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.startsWith("INSERT INTO EVALUATION_REPORTS")) {
                UUID exId = (UUID) params.get(0);
                ReportRow existing = reports.get(exId);
                if (existing == null) {
                    reports.put(exId, new ReportRow(exId, "QUEUED"));
                    return 1;
                }
                if (norm.contains("NOT IN ('QUEUED', 'RUNNING')")
                    && ("QUEUED".equals(existing.state) || "RUNNING".equals(existing.state))) {
                    return 0;
                }
                existing.state = "QUEUED";
                existing.errorMessage = null;
                existing.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("UPDATE EVALUATION_REPORTS SET STATE = 'RUNNING'")) {
                UUID exId = (UUID) params.get(0);
                ReportRow row = reports.get(exId);
                if (row == null) {
                    return 0;
                }
                if (norm.contains("STATE = 'RUNNING' AND UPDATED_AT < NOW()")) {
                    boolean claimable = "QUEUED".equals(row.state)
                        || ("RUNNING".equals(row.state)
                            && row.updatedAt.isBefore(Instant.now().minus(10, ChronoUnit.MINUTES)));
                    if (!claimable) {
                        return 0;
                    }
                } else if (norm.contains("AND STATE = 'QUEUED'") && !"QUEUED".equals(row.state)) {
                    return 0;
                }
                row.state = "RUNNING";
                row.errorMessage = null;
                row.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("UPDATE EVALUATION_REPORTS SET STATE = 'READY'")) {
                ReportRow row = reports.computeIfAbsent((UUID) params.get(3), id -> new ReportRow(id, "READY"));
                row.state = "READY";
                row.modelName = (String) params.get(0);
                row.contentMarkdown = (String) params.get(1);
                row.summaryJson = (String) params.get(2);
                row.errorMessage = null;
                row.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("UPDATE EVALUATION_REPORTS SET STATE = 'FAILED'")) {
                UUID exId = (UUID) params.get(1);
                ReportRow row = reports.computeIfAbsent(exId, id -> new ReportRow(id, "FAILED"));
                if (norm.contains("AND STATE = 'QUEUED'") && !"QUEUED".equals(row.state)) {
                    return 0;
                }
                row.state = "FAILED";
                row.errorMessage = (String) params.get(0);
                row.updatedAt = Instant.now();
                return 1;
            }
            if (norm.startsWith("INSERT INTO INTERVIEWER_MESSAGES")) {
                messages.add(new InterviewerRow(
                    (UUID) params.get(0), (UUID) params.get(1), (String) params.get(2),
                    (Integer) params.get(3), (String) params.get(4), (String) params.get(5),
                    Instant.now().plusNanos(messages.size())));
                return 1;
            }
            throw new UnsupportedOperationException("Unhandled update SQL: " + sql);
        }

        private synchronized List<?> executeQueryRows(String sql, List<Object> params, RowMapper<?> mapper) throws Exception {
            String norm = sql.replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
            if (norm.contains("FROM EVALUATION_REPORTS")) {
                ReportRow row = reports.get((UUID) params.get(0));
                if (row == null) {
                    return List.of();
                }
                return List.of(mapper.mapRow(reportResultSet(row), 0));
            }
            if (norm.contains("FROM INTERVIEWER_MESSAGES")) {
                UUID key = (UUID) params.get(0);
                List<InterviewerRow> matched;
                if (norm.contains("WHERE EXERCISE_ID = ?")) {
                    var stream = messages.stream().filter(r -> key.equals(r.exerciseId()));
                    if (norm.contains("ORDER BY CREATED_AT DESC")) {
                        matched = stream
                            .sorted(Comparator.comparing(InterviewerRow::createdAt).reversed())
                            .limit(80)
                            .sorted(Comparator.comparing(InterviewerRow::createdAt))
                            .toList();
                    } else {
                        matched = stream
                            .sorted(Comparator.comparing(InterviewerRow::createdAt))
                            .limit(80)
                            .toList();
                    }
                } else {
                    matched = messages.stream().filter(r -> key.equals(r.id())).toList();
                }
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < matched.size(); i++) {
                    out.add(mapper.mapRow(interviewerResultSet(matched.get(i)), i));
                }
                return out;
            }
            throw new UnsupportedOperationException("Unhandled query SQL: " + sql);
        }

        private static ResultSet reportResultSet(ReportRow r) {
            Map<String, Object> cols = new HashMap<>();
            cols.put("exercise_id", r.exerciseId.toString());
            cols.put("state", r.state);
            cols.put("model_name", r.modelName);
            cols.put("content_markdown", r.contentMarkdown);
            cols.put("summary_json", r.summaryJson);
            cols.put("error_message", r.errorMessage);
            cols.put("updated_at", Timestamp.from(r.updatedAt));
            return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getString" -> cols.get((String) args[0]);
                    case "getTimestamp" -> cols.get((String) args[0]);
                    default -> throw new UnsupportedOperationException("ResultSet." + method.getName());
                });
        }

        private static ResultSet interviewerResultSet(InterviewerRow r) {
            Map<String, Object> cols = new HashMap<>();
            cols.put("id", r.id().toString());
            cols.put("exercise_id", r.exerciseId().toString());
            cols.put("mode", r.mode());
            cols.put("hint_level", r.hintLevel());
            cols.put("role", r.role());
            cols.put("content", r.content());
            cols.put("created_at", Timestamp.from(r.createdAt()));
            return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getString" -> cols.get((String) args[0]);
                    case "getObject" -> cols.get((String) args[0]);
                    case "getTimestamp" -> cols.get((String) args[0]);
                    default -> throw new UnsupportedOperationException("ResultSet." + method.getName());
                });
        }
    }
}
