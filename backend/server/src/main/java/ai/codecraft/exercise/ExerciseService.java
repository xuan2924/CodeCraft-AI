package ai.codecraft.exercise;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.AppConfig;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.BatchChangeItem;
import ai.codecraft.exercise.ExerciseDtos.CommandRunView;
import ai.codecraft.exercise.ExerciseDtos.CompileErrorView;
import ai.codecraft.exercise.ExerciseDtos.ControlLeaseView;
import ai.codecraft.exercise.ExerciseDtos.CreateExerciseRequest;
import ai.codecraft.exercise.ExerciseDtos.ExerciseSnapshotView;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileContentView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseDtos.GrepResponseView;
import ai.codecraft.exercise.ExerciseDtos.HistoryEntryView;
import ai.codecraft.exercise.ExerciseDtos.HistoryView;
import ai.codecraft.exercise.ExerciseDtos.RestoreRevisionRequest;
import ai.codecraft.exercise.ExerciseDtos.SaveBatchRequest;
import ai.codecraft.exercise.ExerciseDtos.SaveFileRequest;
import ai.codecraft.exercise.ExerciseDtos.TestCaseView;
import ai.codecraft.exercise.ExerciseDtos.TestRunView;
import ai.codecraft.exercise.ExerciseDtos.UpdateSettingsRequest;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.v1.ApplyBatchResponse;
import ai.codecraft.sandbox.v1.FileChange;
import ai.codecraft.sandbox.v1.RunCommandRequest;
import ai.codecraft.sandbox.v1.RunTestRequest;
import ai.codecraft.sandbox.v1.TestSummary;
import ai.codecraft.sandbox.v1.WorkspaceSnapshot;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Core 3-state exercise service (READY -> ACTIVE -> ENDED) with BASE -> CHALLENGE gating,
 * Redis Lua multi-tab control, Go sandbox affinity routing, and SSE real-time broadcasts.
 */
@Service
public class ExerciseService {
    private static final Logger LOG = LoggerFactory.getLogger(ExerciseService.class);
    private static final int MAX_OUTPUT_CHARS = 128 * 1024;

    private final JdbcClient jdbc;
    private final ProblemCatalog problems;
    private final SandboxGateway sandbox;
    private final RedisStateService redis;
    private final SseHub sseHub;
    private final ControlBus controlBus;
    private final ModelConfigService modelConfigs;
    private final ProxyTokenService proxyTokens;
    private final ExecutorService virtualExecutor;
    private final ObjectMapper mapper;
    private final AppProperties properties;
    private final ExerciseStore store;

    @Autowired
    public ExerciseService(
        JdbcClient jdbc,
        ProblemCatalog problems,
        SandboxGateway sandbox,
        RedisStateService redis,
        SseHub sseHub,
        ControlBus controlBus,
        ModelConfigService modelConfigs,
        ProxyTokenService proxyTokens,
        ExecutorService virtualExecutor,
        ObjectMapper mapper,
        AppProperties properties,
        ExerciseStore store
    ) {
        this.jdbc = jdbc;
        this.problems = problems;
        this.sandbox = sandbox;
        this.redis = redis;
        this.sseHub = sseHub;
        this.controlBus = controlBus;
        this.modelConfigs = modelConfigs;
        this.proxyTokens = proxyTokens;
        this.virtualExecutor = virtualExecutor;
        this.mapper = mapper;
        this.properties = properties;
        this.store = store;
    }

    public ExerciseService(
        JdbcClient jdbc,
        ProblemCatalog problems,
        SandboxGateway sandbox,
        RedisStateService redis,
        SseHub sseHub,
        ControlBus controlBus,
        ModelConfigService modelConfigs,
        ProxyTokenService proxyTokens,
        ExecutorService virtualExecutor,
        ObjectMapper mapper,
        AppProperties properties
    ) {
        this(jdbc, problems, sandbox, redis, sseHub, controlBus, modelConfigs, proxyTokens,
            virtualExecutor, mapper, properties, new ExerciseStore(jdbc));
    }

    public ExerciseService(
        JdbcClient jdbc,
        ProblemCatalog problems,
        SandboxGateway sandbox,
        RedisStateService redis,
        SseHub sseHub,
        ModelConfigService modelConfigs,
        ProxyTokenService proxyTokens,
        ExecutorService virtualExecutor,
        ObjectMapper mapper,
        AppProperties properties
    ) {
        this(jdbc, problems, sandbox, redis, sseHub, new ControlBus(redis, mapper),
            modelConfigs, proxyTokens, virtualExecutor, mapper, properties, new ExerciseStore(jdbc));
    }

    public ExerciseService(
        JdbcClient jdbc,
        ProblemCatalog problems,
        SandboxGateway sandbox,
        RedisStateService redis,
        SseHub sseHub,
        ModelConfigService modelConfigs,
        ProxyTokenService proxyTokens,
        ExecutorService virtualExecutor,
        ObjectMapper mapper
    ) {
        this(jdbc, problems, sandbox, redis, sseHub, new ControlBus(redis, mapper),
            modelConfigs, proxyTokens, virtualExecutor, mapper, null, new ExerciseStore(jdbc));
    }

    public List<ExerciseView> list(UserSession user) {
        return store.list(user.userId());
    }

    public ExerciseView requireOwned(UUID userId, UUID exerciseId) {
        return store.requireOwned(userId, exerciseId);
    }

    public Optional<String> findStateForOwner(UUID userId, UUID exerciseId) {
        return store.findStateForOwner(userId, exerciseId);
    }

    public ExerciseView requireById(UUID exerciseId) {
        return store.requireById(exerciseId);
    }

    public ExerciseView create(UserSession user, CreateExerciseRequest req) {
        if (req == null || req.problemId() == null || req.problemId().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "problemId is required");
        }
        ProblemCatalog.ProblemDefinition def = problems.require(req.problemId().trim());

        int maxUnfinished = properties != null ? properties.maxUnfinishedExercises() : 5;
        if (store.countUnfinished(user.userId()) >= maxUnfinished) {
            throw new BusinessException(ErrorCode.CONFLICT,
                "Maximum unfinished exercises limit reached (" + maxUnfinished + ")");
        }

        UUID id = UUID.randomUUID();
        String nodeId = sandbox.pickNodeId();
        UUID modelId = req.selectedModelId();
        if (modelId == null) {
            modelId = modelConfigs.resolveDefaultPersonal(user.userId()).map(t -> t.configId()).orElse(null);
        }
        String approvalMode = "ASK".equalsIgnoreCase(req.approvalMode()) ? "ASK" : "AUTO";

        // Provision remote workspace outside any DB transaction; compensate if DB persistence fails.
        WorkspaceSnapshot snap = sandbox.createWorkspace(nodeId, id.toString(), def.summary().id());
        try {
            return store.insertCreatedExercise(
                id,
                user.userId(),
                def.summary().id(),
                def.summary().title(),
                nodeId,
                snap.getRevision(),
                def.summary().durationSeconds(),
                modelId,
                approvalMode,
                maxUnfinished
            );
        } catch (Throwable ex) {
            compensateDeleteWorkspace(nodeId, id);
            throw ex;
        }
    }

    public ExerciseView start(UserSession user, UUID exerciseId, String controlToken) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        redis.verifyControl(exerciseId, user.userId(), controlToken);
        if ("ENDED".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Ended exercise cannot be restarted");
        }
        ExerciseStore.TransitionResult res = store.markActiveIfReady(user.userId(), exerciseId);
        if (res.changed()) {
            AppConfig.afterCommit(() ->
                sseHub.broadcast(exerciseId, "exercise_state", Map.of("state", "ACTIVE", "stage", res.exercise().stage())));
        }
        return res.exercise();
    }

    public ExerciseView advanceChallenge(UserSession user, UUID exerciseId, String controlToken) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        redis.verifyControl(exerciseId, user.userId(), controlToken);
        requireActive(ex);
        ExerciseStore.TransitionResult res = store.advanceToChallenge(user.userId(), exerciseId);
        if (res.changed()) {
            AppConfig.afterCommit(() ->
                sseHub.broadcast(exerciseId, "exercise_state", Map.of("state", "ACTIVE", "stage", "CHALLENGE")));
        }
        return res.exercise();
    }

    public ExerciseView end(UserSession user, UUID exerciseId, String controlToken) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        redis.verifyControl(exerciseId, user.userId(), controlToken);
        if ("READY".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT,
                "Cannot end exercise before it has started (current: READY)");
        }
        ExerciseStore.TransitionResult res = store.markEndedAndQueueReport(user.userId(), exerciseId);
        if (res.changed()) {
            AppConfig.afterCommit(() -> {
                redis.enqueueReport(exerciseId, user.userId());
                controlBus.send(exerciseId, "EXERCISE_ENDED", Map.of());
                sseHub.broadcast(exerciseId, "exercise_state",
                    Map.of("state", "ENDED", "stage", res.exercise().stage(), "reportState", "QUEUED"));
            });
        }
        return res.exercise();
    }

    public void delete(UserSession user, UUID exerciseId, String controlToken) {
        redis.verifyControl(exerciseId, user.userId(), controlToken);
        ExerciseView ex = store.deleteOwned(user.userId(), exerciseId);
        AppConfig.afterCommit(() -> {
            redis.releaseControl(exerciseId);
            controlBus.send(exerciseId, "EXERCISE_ENDED", Map.of());
            try {
                sandbox.deleteWorkspace(ex.sandboxNodeId(), exerciseId.toString());
            } catch (Exception ignored) {
                // Best-effort cleanup if sandbox already evicted
            }
        });
    }

    public ExerciseView updateSettings(UserSession user, UUID exerciseId, String controlToken, UpdateSettingsRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Settings payload is required");
        }
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        if ("ENDED".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Ended exercise settings cannot be modified");
        }
        redis.verifyControl(exerciseId, user.userId(), controlToken);
        return store.updateSettings(user.userId(), exerciseId, req);
    }

    private void compensateDeleteWorkspace(String nodeId, UUID exerciseId) {
        try {
            sandbox.deleteWorkspace(nodeId, exerciseId.toString());
        } catch (Exception cleanupEx) {
            LOG.warn("Failed to compensate remote workspace {} on node {} after DB failure: {}",
                exerciseId, nodeId, cleanupEx.getMessage());
        }
    }

    // --- Multi-Tab Control ---

    public ControlLeaseView acquireControl(UserSession user, UUID exerciseId, String existingToken) {
        requireOwned(user.userId(), exerciseId);
        var lease = redis.acquireControl(exerciseId, user.userId(), existingToken);
        return new ControlLeaseView(lease.status(), lease.token(), lease.generation());
    }

    public ControlLeaseView takeoverControl(UserSession user, UUID exerciseId) {
        return takeoverControl(user, exerciseId, null);
    }

    public ControlLeaseView takeoverControl(UserSession user, UUID exerciseId, Long expectedGeneration) {
        requireOwned(user.userId(), exerciseId);
        var lease = expectedGeneration != null
            ? redis.takeoverControl(exerciseId, user.userId(), expectedGeneration)
            : redis.takeoverControl(exerciseId, user.userId());
        sseHub.broadcast(exerciseId, "control_changed", Map.of("generation", lease.generation()));
        controlBus.send(exerciseId, "CONTROL_TAKEN", Map.of("generation", lease.generation()));
        return new ControlLeaseView(lease.status(), lease.token(), lease.generation());
    }

    public long verifyControl(UUID userId, UUID exerciseId, String controlToken) {
        return redis.verifyControl(exerciseId, userId, controlToken);
    }

    // --- Workspace Files / Grep / History ---

    public ExerciseSnapshotView getSnapshot(UserSession user, UUID exerciseId) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        ProblemCatalog.ProblemDefinition def = problems.require(ex.problemId());
        WorkspaceSnapshot ws = sandbox.getWorkspace(ex.sandboxNodeId(), exerciseId.toString());
        FileTreeView files = new FileTreeView(
            ws.getRevision(), ws.getPathsList(), ws.getContentSha256Map(), def.summary().editableRoots());
        List<TestRunView> tests = listTestRuns(exerciseId, 20);
        List<CommandRunView> cmds = listCommandRuns(exerciseId, 20);
        boolean basePassed = hasPassedBase(exerciseId);
        String reportState = jdbc.sql("SELECT state FROM evaluation_reports WHERE exercise_id = ?")
            .param(exerciseId).query(String.class).optional().orElse(null);
        String chalReadme = "CHALLENGE".equals(ex.stage()) || "ENDED".equals(ex.state()) ? def.challengeReadme() : "";
        return new ExerciseSnapshotView(
            ex, def.baseReadme(), chalReadme, def.summary().editableRoots(),
            files, tests, cmds, redis.currentGeneration(exerciseId), basePassed, reportState);
    }

    public FileTreeView listFiles(UUID userId, UUID exerciseId) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        ProblemCatalog.ProblemDefinition def = problems.require(ex.problemId());
        WorkspaceSnapshot ws = sandbox.getWorkspace(ex.sandboxNodeId(), exerciseId.toString());
        return new FileTreeView(ws.getRevision(), ws.getPathsList(), ws.getContentSha256Map(), def.summary().editableRoots());
    }

    public FileContentView readFile(UUID userId, UUID exerciseId, String path) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        var res = sandbox.readFile(ex.sandboxNodeId(), exerciseId.toString(), path);
        return new FileContentView(res.getPath(), res.getContent(), res.getContentSha256(), res.getRevision());
    }

    public FileTreeView saveFile(UserSession user, UUID exerciseId, String controlToken, SaveFileRequest req) {
        long fence = redis.verifyControl(exerciseId, user.userId(), controlToken);
        return applyChangesInternal(user.userId(), exerciseId, fence, req.expectedRevision(),
            req.commitMessage() == null ? "save " + req.path() : req.commitMessage(),
            List.of(new BatchChangeItem(req.path(), "UPDATE", req.content())));
    }

    public FileTreeView saveBatch(UserSession user, UUID exerciseId, String controlToken, SaveBatchRequest req) {
        long fence = redis.verifyControl(exerciseId, user.userId(), controlToken);
        return applyChangesInternal(user.userId(), exerciseId, fence, req.expectedRevision(),
            req.commitMessage(), req.changes());
    }

    /** Used by Copilot tools after verifying active exercise and current fence epoch. */
    public FileTreeView applyChangesInternal(UUID userId, UUID exerciseId, long fenceEpoch,
                                             long expectedRevision, String commitMessage, List<BatchChangeItem> items) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        requireActive(ex);
        ProblemCatalog.ProblemDefinition def = problems.require(ex.problemId());
        List<FileChange> changes = items.stream()
            .map(i -> FileChange.newBuilder()
                .setPath(i.path())
                .setKind(i.kind() == null ? "UPDATE" : i.kind())
                .setContent(i.content() == null ? "" : i.content())
                .build())
            .toList();
        ApplyBatchResponse res = sandbox.applyBatch(
            ex.sandboxNodeId(), exerciseId.toString(), expectedRevision, fenceEpoch, commitMessage, changes);
        if (res.getChanged()) {
            updateRevision(exerciseId, res.getRevision());
            sseHub.broadcast(exerciseId, "workspace_updated", Map.of(
                "revision", res.getRevision(),
                "paths", res.getPathsList(),
                "hashes", res.getContentSha256Map()
            ));
        }
        return new FileTreeView(res.getRevision(), res.getPathsList(), res.getContentSha256Map(), def.summary().editableRoots());
    }

    public GrepResponseView grep(UUID userId, UUID exerciseId, String pattern, String pathPrefix,
                                 boolean isRegex, int contextLines, int limit) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        var res = sandbox.grep(ex.sandboxNodeId(), exerciseId.toString(), pattern, pathPrefix, isRegex, contextLines, limit);
        return new GrepResponseView(res.getRevision(), res.getLinesList(), res.getTruncated());
    }

    public HistoryView history(UUID userId, UUID exerciseId, int limit, String commitHash) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        var res = sandbox.history(ex.sandboxNodeId(), exerciseId.toString(), limit, commitHash);
        List<HistoryEntryView> entries = res.getEntriesList().stream()
            .map(e -> new HistoryEntryView(e.getCommitHash(), e.getRevision(), e.getMessage(), e.getTimestampUnixMillis()))
            .toList();
        return new HistoryView(res.getCurrentRevision(), entries, res.getDiff());
    }

    public FileTreeView restore(UserSession user, UUID exerciseId, String controlToken, RestoreRevisionRequest req) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        long fence = redis.verifyControl(exerciseId, user.userId(), controlToken);
        requireActive(ex);
        ProblemCatalog.ProblemDefinition def = problems.require(ex.problemId());
        var res = sandbox.restoreRevision(
            ex.sandboxNodeId(), exerciseId.toString(), req.expectedRevision(), fence, req.commitHash(), req.mode());
        if (res.getChanged()) {
            updateRevision(exerciseId, res.getRevision());
            sseHub.broadcast(exerciseId, "workspace_updated", Map.of(
                "revision", res.getRevision(),
                "paths", res.getPathsList(),
                "hashes", res.getContentSha256Map()
            ));
        }
        return new FileTreeView(res.getRevision(), res.getPathsList(), res.getContentSha256Map(), def.summary().editableRoots());
    }

    // --- Test & Command Execution ---

    public TestRunView startTestAsync(UserSession user, UUID exerciseId, String controlToken, long expectedRevision) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        long fence = redis.verifyControl(exerciseId, user.userId(), controlToken);
        requireActive(ex);
        return launchTest(ex, fence, expectedRevision, false).join();
    }

    public TestRunView runTestSync(UUID userId, UUID exerciseId, long fenceEpoch) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        requireActive(ex);
        return launchTest(ex, fenceEpoch, 0L, true).join();
    }

    private CompletableFuture<TestRunView> launchTest(ExerciseView ex, long fenceEpoch, long expectedRev, boolean waitDone) {
        UUID runId = UUID.randomUUID();
        String target = "CHALLENGE".equals(ex.stage()) ? "CHALLENGE" : "BASE";
        long rev = expectedRev > 0 ? expectedRev : ex.revision();
        jdbc.sql("""
            INSERT INTO test_runs (id, exercise_id, target, revision, state)
            VALUES (?, ?, ?, ?, 'RUNNING')
            """)
            .params(runId, ex.id(), target, rev)
            .update();
        sseHub.broadcast(ex.id(), "test_started", Map.of("runId", runId, "target", target, "revision", rev));

        CompletableFuture<TestRunView> doneFuture = new CompletableFuture<>();
        virtualExecutor.execute(() -> {
            try {
                StringBuilder output = new StringBuilder();
                TestSummary[] summaryHolder = new TestSummary[1];
                String[] errorHolder = new String[1];
                try {
                    RunTestRequest grpcReq = RunTestRequest.newBuilder()
                        .setExerciseId(ex.id().toString())
                        .setExecutionId(runId.toString())
                        .setProblemId(ex.problemId())
                        .setTarget(target)
                        .setExpectedRevision(Math.max(0L, expectedRev))
                        .setFenceEpoch(Math.max(0L, fenceEpoch))
                        .build();
                    sandbox.runTest(ex.sandboxNodeId(), grpcReq, ev -> {
                        switch (ev.getType()) {
                            case "OUTPUT" -> {
                                String chunk = ev.getData().toString(StandardCharsets.UTF_8);
                                appendBounded(output, chunk);
                                sseHub.broadcast(ex.id(), "test_output", Map.of("runId", runId, "chunk", chunk));
                            }
                            case "TEST_DONE" -> summaryHolder[0] = ev.getTestSummary();
                            case "ERROR" -> errorHolder[0] = ev.getErrorMessage();
                            default -> { }
                        }
                    });
                } catch (Exception exErr) {
                    errorHolder[0] = exErr.getMessage();
                }

                TestSummary sum = summaryHolder[0];
                String state = sum != null ? sum.getState() : "ERROR";
                int passed = sum != null ? sum.getPassed() : 0;
                int failed = sum != null ? sum.getFailed() : 0;
                int errors = sum != null ? sum.getErrors() : 1;
                int skipped = sum != null ? sum.getSkipped() : 0;
                long compileMs = sum != null ? sum.getCompileMs() : 0L;
                long testMs = sum != null ? sum.getTestMs() : 0L;
                long actualRev = sum != null && sum.getRevision() > 0 ? sum.getRevision() : rev;
                if (errorHolder[0] != null && !errorHolder[0].isBlank()) {
                    appendBounded(output, "\n" + errorHolder[0]);
                }
                List<CompileErrorView> compErrs = sum == null ? List.of() : sum.getCompileErrorsList().stream()
                    .map(c -> new CompileErrorView(c.getFile(), c.getLine(), c.getColumn(), c.getMessage())).toList();
                List<TestCaseView> cases = sum == null ? List.of() : sum.getCasesList().stream()
                    .map(c -> new TestCaseView(c.getName(), c.getStatus(), c.getMessage(), c.getDurationMs())).toList();

                jdbc.sql("""
                    UPDATE test_runs
                    SET revision=?, state=?, passed_count=?, failed_count=?, error_count=?, skipped_count=?,
                        compile_ms=?, test_ms=?, compile_errors_json=?::jsonb, cases_json=?::jsonb, output=?, finished_at=now()
                    WHERE id=?
                    """)
                    .params(actualRev, state, passed, failed, errors, skipped, compileMs, testMs,
                        AppConfig.toJson(mapper, compErrs), AppConfig.toJson(mapper, cases), output.toString(), runId)
                    .update();

                TestRunView finished = findTestRun(runId);
                try {
                    sseHub.broadcast(ex.id(), "test_finished", finished);
                } catch (Exception broadcastEx) {
                    LOG.warn("Failed to broadcast test_finished for run {}: {}", runId, broadcastEx.getMessage());
                }
                doneFuture.complete(finished);
            } catch (Throwable t) {
                LOG.error("Test run {} failed during completion", runId, t);
                doneFuture.completeExceptionally(t);
            } finally {
                if (!doneFuture.isDone()) {
                    doneFuture.completeExceptionally(
                        new IllegalStateException("Test run " + runId + " terminated without completion"));
                }
            }
        });

        if (waitDone) {
            return doneFuture;
        }
        return CompletableFuture.completedFuture(findTestRun(runId));
    }

    public CommandRunView startCommandAsync(UserSession user, UUID exerciseId, String controlToken, String command, String dir) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        long fence = redis.verifyControl(exerciseId, user.userId(), controlToken);
        requireActive(ex);
        return launchCommand(ex, fence, "USER", command, dir, false).join();
    }

    public CommandRunView runCommandSync(UUID userId, UUID exerciseId, long fenceEpoch, String command, String dir) {
        ExerciseView ex = requireOwned(userId, exerciseId);
        requireActive(ex);
        return launchCommand(ex, fenceEpoch, "COPILOT", command, dir, true).join();
    }

    private CompletableFuture<CommandRunView> launchCommand(
        ExerciseView ex, long fenceEpoch, String source, String command, String dir, boolean waitDone
    ) {
        if (command == null || command.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "command is required");
        }
        UUID runId = UUID.randomUUID();
        String cleanDir = dir == null ? "" : dir.trim();
        jdbc.sql("""
            INSERT INTO command_runs (id, exercise_id, source, command, directory, state, base_revision)
            VALUES (?, ?, ?, ?, ?, 'RUNNING', ?)
            """)
            .params(runId, ex.id(), source, command, cleanDir, ex.revision())
            .update();
        sseHub.broadcast(ex.id(), "command_started", Map.of("runId", runId, "source", source, "command", command));

        String proxyToken = issueProxyTokenIfAvailable(ex);
        CompletableFuture<CommandRunView> doneFuture = new CompletableFuture<>();
        virtualExecutor.execute(() -> {
            StringBuilder output = new StringBuilder();
            String state = "EXITED";
            Integer exitCode = 0;
            Long resultRev = ex.revision();
            List<String> changedPaths = List.of();
            try {
                RunCommandRequest grpcReq = RunCommandRequest.newBuilder()
                    .setExerciseId(ex.id().toString())
                    .setExecutionId(runId.toString())
                    .setProblemId(ex.problemId())
                    .setCommand(command)
                    .setDirectory(cleanDir)
                    .setFenceEpoch(Math.max(0L, fenceEpoch))
                    .setLlmProxyToken(proxyToken)
                    .build();
                final String[] stHolder = {"EXITED"};
                final Integer[] codeHolder = {0};
                final Long[] revHolder = {ex.revision()};
                @SuppressWarnings("unchecked")
                final List<String>[] changedHolder = new List[]{List.of()};
                sandbox.runCommand(ex.sandboxNodeId(), grpcReq, ev -> {
                    switch (ev.getType()) {
                        case "OUTPUT" -> {
                            String chunk = ev.getData().toString(StandardCharsets.UTF_8);
                            appendBounded(output, chunk);
                            sseHub.broadcast(ex.id(), "command_output", Map.of(
                                "runId", runId, "channel", ev.getChannel(), "chunk", chunk));
                        }
                        case "COMMAND_DONE" -> {
                            var s = ev.getCommandSummary();
                            stHolder[0] = s.getState();
                            codeHolder[0] = s.getExitCode();
                            revHolder[0] = s.getResultRevision();
                            changedHolder[0] = s.getChangedPathsList();
                        }
                        case "ERROR" -> {
                            stHolder[0] = "ERROR";
                            codeHolder[0] = -1;
                            appendBounded(output, "\n" + ev.getErrorMessage());
                        }
                        default -> { }
                    }
                });
                state = stHolder[0];
                exitCode = codeHolder[0];
                resultRev = revHolder[0];
                changedPaths = changedHolder[0];
            } catch (Exception exErr) {
                state = "ERROR";
                exitCode = -1;
                appendBounded(output, "\n" + exErr.getMessage());
            }

            if (resultRev != null && resultRev > ex.revision()) {
                updateRevision(ex.id(), resultRev);
                try {
                    var ws = sandbox.getWorkspace(ex.sandboxNodeId(), ex.id().toString());
                    sseHub.broadcast(ex.id(), "workspace_updated", Map.of(
                        "revision", ws.getRevision(), "paths", ws.getPathsList(), "hashes", ws.getContentSha256Map()));
                } catch (Exception ignored) {
                    // ignore
                }
            }
            jdbc.sql("""
                UPDATE command_runs
                SET state=?, exit_code=?, result_revision=?, changed_paths_json=?::jsonb, output=?, finished_at=now()
                WHERE id=?
                """)
                .params(state, exitCode, resultRev, AppConfig.toJson(mapper, changedPaths), output.toString(), runId)
                .update();
            CommandRunView finished = findCommandRun(runId);
            sseHub.broadcast(ex.id(), "command_finished", finished);
            doneFuture.complete(finished);
        });

        if (waitDone) {
            return doneFuture;
        }
        return CompletableFuture.completedFuture(findCommandRun(runId));
    }

    public void stopExecution(UserSession user, UUID exerciseId, String controlToken, String executionId) {
        ExerciseView ex = requireOwned(user.userId(), exerciseId);
        redis.verifyControl(exerciseId, user.userId(), controlToken);
        sandbox.stopExecution(ex.sandboxNodeId(), exerciseId.toString(), executionId);
    }

    public String issueProxyTokenIfAvailable(ExerciseView ex) {
        UUID modelId = ex.selectedModelId();
        if (modelId == null) {
            modelId = modelConfigs.resolveDefaultPersonal(ex.userId()).map(t -> t.configId()).orElse(null);
        }
        if (modelId == null) {
            return "";
        }
        return proxyTokens.issue(ex.userId(), ex.id(), modelId);
    }

    public List<TestRunView> listTestRuns(UUID exerciseId, int limit) {
        return jdbc.sql("""
            SELECT id, target, revision, state, passed_count, failed_count, error_count, skipped_count,
                   compile_ms, test_ms, compile_errors_json, cases_json, output, started_at, finished_at
            FROM test_runs WHERE exercise_id = ? ORDER BY started_at DESC LIMIT ?
            """)
            .params(exerciseId, limit)
            .query(this::mapTestRun)
            .list();
    }

    public List<CommandRunView> listCommandRuns(UUID exerciseId, int limit) {
        return jdbc.sql("""
            SELECT id, source, command, directory, state, exit_code, base_revision, result_revision,
                   changed_paths_json, output, started_at, finished_at
            FROM command_runs WHERE exercise_id = ? ORDER BY started_at DESC LIMIT ?
            """)
            .params(exerciseId, limit)
            .query(this::mapCommandRun)
            .list();
    }

    public boolean hasPassedBase(UUID exerciseId) {
        return store.hasPassedBase(exerciseId);
    }

    public void updateRevision(UUID exerciseId, long revision) {
        store.updateRevision(exerciseId, revision);
    }

    private TestRunView findTestRun(UUID id) {
        return jdbc.sql("""
            SELECT id, target, revision, state, passed_count, failed_count, error_count, skipped_count,
                   compile_ms, test_ms, compile_errors_json, cases_json, output, started_at, finished_at
            FROM test_runs WHERE id = ?
            """)
            .param(id)
            .query(this::mapTestRun)
            .single();
    }

    private CommandRunView findCommandRun(UUID id) {
        return jdbc.sql("""
            SELECT id, source, command, directory, state, exit_code, base_revision, result_revision,
                   changed_paths_json, output, started_at, finished_at
            FROM command_runs WHERE id = ?
            """)
            .param(id)
            .query(this::mapCommandRun)
            .single();
    }

    private void requireActive(ExerciseView ex) {
        if (!"ACTIVE".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Exercise must be ACTIVE (current: " + ex.state() + ")");
        }
    }

    private TestRunView mapTestRun(ResultSet rs, int row) throws SQLException {
        return new TestRunView(
            UUID.fromString(rs.getString("id")),
            rs.getString("target"),
            rs.getLong("revision"),
            rs.getString("state"),
            rs.getInt("passed_count"),
            rs.getInt("failed_count"),
            rs.getInt("error_count"),
            rs.getInt("skipped_count"),
            rs.getLong("compile_ms"),
            rs.getLong("test_ms"),
            readJson(rs.getString("compile_errors_json"), new TypeReference<List<CompileErrorView>>() {}, List.of()),
            readJson(rs.getString("cases_json"), new TypeReference<List<TestCaseView>>() {}, List.of()),
            rs.getString("output"),
            toInstant(rs.getTimestamp("started_at")),
            toInstant(rs.getTimestamp("finished_at"))
        );
    }

    private CommandRunView mapCommandRun(ResultSet rs, int row) throws SQLException {
        return new CommandRunView(
            UUID.fromString(rs.getString("id")),
            rs.getString("source"),
            rs.getString("command"),
            rs.getString("directory"),
            rs.getString("state"),
            (Integer) rs.getObject("exit_code"),
            rs.getLong("base_revision"),
            (Long) rs.getObject("result_revision"),
            readJson(rs.getString("changed_paths_json"), new TypeReference<List<String>>() {}, List.of()),
            rs.getString("output"),
            toInstant(rs.getTimestamp("started_at")),
            toInstant(rs.getTimestamp("finished_at"))
        );
    }

    private <T> T readJson(String raw, TypeReference<T> ref, T fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return mapper.readValue(raw, ref);
        } catch (Exception ex) {
            LOG.debug("JSON decode fallback: {}", ex.getMessage());
            return fallback;
        }
    }

    private static void appendBounded(StringBuilder sb, String chunk) {
        if (chunk == null || sb.length() >= MAX_OUTPUT_CHARS) {
            return;
        }
        int take = Math.min(chunk.length(), MAX_OUTPUT_CHARS - sb.length());
        sb.append(chunk, 0, take);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
