package ai.codecraft.ai;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.AppConfig;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseDtos.TestRunView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.StreamCallbacks;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Redis Streams consumer group worker for asynchronous Markdown evaluation reports.
 * Replaces RabbitMQ, Outbox 500ms polling, and V63 hidden DB triggers.
 * Strictly anchors every report to verified hidden test facts and wraps candidate content in <untrusted_content>.
 */
@Service
public class EvaluatorService {
    private static final Logger LOG = LoggerFactory.getLogger(EvaluatorService.class);

    private final JdbcClient jdbc;
    private final ExerciseService exercises;
    private final ProblemCatalog problems;
    private final ModelConfigService modelConfigs;
    private final ModelGateway gateway;
    private final RedisStateService redis;
    private final SseHub sseHub;
    private final ExecutorService virtualExecutor;
    private final ObjectMapper mapper;
    private final String authorityPrompt;
    private final String consumerName = "eval-" + UUID.randomUUID().toString().substring(0, 8);
    private final AtomicBoolean running = new AtomicBoolean(true);

    public EvaluatorService(
        JdbcClient jdbc,
        ExerciseService exercises,
        ProblemCatalog problems,
        ModelConfigService modelConfigs,
        ModelGateway gateway,
        RedisStateService redis,
        SseHub sseHub,
        ExecutorService virtualExecutor,
        ObjectMapper mapper
    ) {
        this.jdbc = jdbc;
        this.exercises = exercises;
        this.problems = problems;
        this.modelConfigs = modelConfigs;
        this.gateway = gateway;
        this.redis = redis;
        this.sseHub = sseHub;
        this.virtualExecutor = virtualExecutor;
        this.mapper = mapper;
        this.authorityPrompt = loadAuthority().replace("{{role}}", "EVALUATOR");
    }

    public record ReportView(
        UUID exerciseId,
        String state,
        String modelName,
        String contentMarkdown,
        String summaryJson,
        String errorMessage,
        Instant updatedAt
    ) {}

    @PostConstruct
    public void startWorker() {
        virtualExecutor.execute(this::consumeLoop);
    }

    @PreDestroy
    public void stopWorker() {
        running.set(false);
    }

    public Optional<ReportView> getReport(UserSession user, UUID exerciseId) {
        exercises.requireOwned(user.userId(), exerciseId);
        return findReport(exerciseId);
    }

    public ReportView retryReport(UserSession user, UUID exerciseId, String controlToken) {
        ExerciseView ex = exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        if (!"ENDED".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Report can only be generated after exercise ends");
        }
        jdbc.sql("""
            INSERT INTO evaluation_reports (exercise_id, state, error_message)
            VALUES (?, 'QUEUED', NULL)
            ON CONFLICT (exercise_id) DO UPDATE SET state = 'QUEUED', error_message = NULL, updated_at = now()
            """)
            .param(exerciseId)
            .update();
        redis.enqueueReport(exerciseId, user.userId());
        return findReport(exerciseId).orElseThrow();
    }

    private void consumeLoop() {
        while (running.get()) {
            try {
                redis.ensureReportStreamGroup();
                List<MapRecord<String, Object, Object>> batch = redis.readReportBatch(consumerName, Duration.ofSeconds(2));
                for (var record : batch) {
                    String recordId = record.getId().getValue();
                    try {
                        Object exRaw = record.getValue().get("exerciseId");
                        Object userRaw = record.getValue().get("userId");
                        if (exRaw != null && userRaw != null) {
                            generateReport(UUID.fromString(String.valueOf(exRaw)), UUID.fromString(String.valueOf(userRaw)));
                        }
                    } catch (Exception ex) {
                        LOG.warn("Report stream record {} failed: {}", recordId, ex.getMessage());
                    } finally {
                        redis.ackReport(recordId);
                    }
                }
            } catch (Exception ex) {
                if (running.get()) {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    public void generateReport(UUID exerciseId, UUID userId) {
        jdbc.sql("UPDATE evaluation_reports SET state = 'RUNNING', error_message = NULL, updated_at = now() WHERE exercise_id = ?")
            .param(exerciseId).update();
        sseHub.broadcast(exerciseId, "report_state", Map.of("state", "RUNNING"));
        try {
            ExerciseView ex = exercises.requireById(exerciseId);
            ProblemCatalog.ProblemDefinition prob = problems.require(ex.problemId());
            List<TestRunView> tests = exercises.listTestRuns(exerciseId, 20);
            ModelTarget target = modelConfigs.resolvePlatformRole("EVALUATOR");

            Map<String, Object> facts = buildObjectiveFacts(ex, tests);
            String evidencePrompt = buildEvaluationPrompt(ex, prob, tests, facts);
            String sys = authorityPrompt + "\n\n"
                + "Write a clear, structured Chinese/English Markdown engineering evaluation report with sections:\n"
                + "## 1. 客观测试结果总览 (anchored strictly to the verified test facts below)\n"
                + "## 2. 工程设计与代码质量评估\n"
                + "## 3. AI 结对协作与调试过程复盘\n"
                + "## 4. 改进建议与综合评语\n"
                + "Never claim a test passed unless the authoritative test facts show PASSED.";

            StringBuilder mdBuf = new StringBuilder();
            ChatResult res = gateway.streamChat(userId, exerciseId, "EVALUATOR", target,
                List.of(SystemMessage.from(sys), UserMessage.from(evidencePrompt)),
                List.of(), null,
                new StreamCallbacks(
                    delta -> {
                        mdBuf.append(delta);
                        sseHub.broadcast(exerciseId, "report_delta", Map.of("delta", delta));
                    },
                    think -> { },
                    tool -> { }
                ));
            String rawMarkdown = res.aiMessage() != null && res.aiMessage().text() != null
                ? res.aiMessage().text() : mdBuf.toString();
            String markdown = anchorReportMarkdown(ex, tests, facts, rawMarkdown);

            jdbc.sql("""
                UPDATE evaluation_reports
                SET state = 'READY', model_name = ?, content_markdown = ?, summary_json = ?::jsonb,
                    error_message = NULL, updated_at = now()
                WHERE exercise_id = ?
                """)
                .params(target.modelId(), markdown, AppConfig.toJson(mapper, facts), exerciseId)
                .update();
            ReportView ready = findReport(exerciseId).orElseThrow();
            sseHub.broadcast(exerciseId, "report_ready", ready);
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? "Report generation failed" : ex.getMessage();
            jdbc.sql("UPDATE evaluation_reports SET state = 'FAILED', error_message = ?, updated_at = now() WHERE exercise_id = ?")
                .params(msg, exerciseId).update();
            sseHub.broadcast(exerciseId, "report_state", Map.of("state", "FAILED", "error", msg));
        }
    }

    private Map<String, Object> buildObjectiveFacts(ExerciseView ex, List<TestRunView> tests) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("problemId", ex.problemId());
        facts.put("stageReached", ex.stage());
        facts.put("totalTestRuns", tests.size());
        TestRunView bestBase = tests.stream().filter(t -> "BASE".equals(t.target())).findFirst().orElse(null);
        TestRunView bestChal = tests.stream().filter(t -> "CHALLENGE".equals(t.target())).findFirst().orElse(null);
        facts.put("basePassed", tests.stream().anyMatch(t -> "BASE".equals(t.target()) && "PASSED".equals(t.state())));
        facts.put("challengePassed", tests.stream().anyMatch(t -> "CHALLENGE".equals(t.target()) && "PASSED".equals(t.state())));
        if (bestBase != null) {
            facts.put("latestBase", buildSuiteFact(bestBase));
        }
        if (bestChal != null) {
            facts.put("latestChallenge", buildSuiteFact(bestChal));
        }
        return facts;
    }

    private static Map<String, Object> buildSuiteFact(TestRunView run) {
        int passed = Math.max(0, run.passedCount());
        int failed = Math.max(0, run.failedCount());
        int errors = Math.max(0, run.errorCount());
        int skipped = Math.max(0, run.skippedCount());
        int total = passed + failed + errors + skipped;
        double passRate = total == 0 ? 0.0 : Math.round((passed * 1000.0) / total) / 10.0;
        Map<String, Object> suite = new LinkedHashMap<>();
        suite.put("state", run.state());
        suite.put("passed", passed);
        suite.put("failed", failed);
        suite.put("errors", errors);
        suite.put("skipped", skipped);
        suite.put("total", total);
        suite.put("passRate", passRate);
        suite.put("compileMs", run.compileMs());
        suite.put("testMs", run.testMs());
        return suite;
    }

    private static String anchorReportMarkdown(
        ExerciseView ex, List<TestRunView> tests, Map<String, Object> facts, String modelMarkdown
    ) {
        TestRunView latestBase = tests.stream().filter(t -> "BASE".equals(t.target())).findFirst().orElse(null);
        TestRunView latestChal = tests.stream().filter(t -> "CHALLENGE".equals(t.target())).findFirst().orElse(null);
        boolean basePassed = Boolean.TRUE.equals(facts.get("basePassed"));
        boolean challengePassed = Boolean.TRUE.equals(facts.get("challengePassed"));

        StringBuilder sb = new StringBuilder();
        sb.append("## 平台核验客观事实（冻结 test_runs 快照，不可篡改）\n\n");
        sb.append("- **题目**: `").append(ex.problemId()).append("`\n");
        sb.append("- **到达阶段**: `").append(ex.stage()).append("`\n");
        sb.append("- **隐藏测试总运行次数**: ").append(tests.size()).append('\n');
        sb.append("- **BASE 是否曾通过**: ").append(basePassed ? "YES" : "NO").append('\n');
        sb.append("- **CHALLENGE 是否曾通过**: ").append(challengePassed ? "YES" : "NO").append("\n\n");
        sb.append("| 阶段 | 最新状态 | 通过 | 失败 | 错误 | 跳过 | 通过率 | 编译耗时 | 测试耗时 |\n");
        sb.append("| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        sb.append(formatSuiteRow("BASE", latestBase)).append('\n');
        sb.append(formatSuiteRow("CHALLENGE", latestChal)).append("\n\n");
        sb.append("> 以上数据由平台后端直接从冻结的 `test_runs` 记录生成，AI 模型输出不可改写。\n\n");
        sb.append("---\n\n");
        String body = modelMarkdown == null ? "" : modelMarkdown.trim();
        if (!body.isEmpty()) {
            sb.append(body);
        }
        return sb.toString();
    }

    private static String formatSuiteRow(String target, TestRunView run) {
        if (run == null) {
            return "| " + target + " | NOT_RUN | 0 | 0 | 0 | 0 | 0.0% | - | - |";
        }
        int passed = Math.max(0, run.passedCount());
        int failed = Math.max(0, run.failedCount());
        int errors = Math.max(0, run.errorCount());
        int skipped = Math.max(0, run.skippedCount());
        int total = passed + failed + errors + skipped;
        double rate = total == 0 ? 0.0 : (passed * 100.0) / total;
        return String.format(Locale.ROOT,
            "| %s | %s | %d | %d | %d | %d | %.1f%% | %dms | %dms |",
            target, run.state(), passed, failed, errors, skipped, rate, run.compileMs(), run.testMs());
    }

    private String buildEvaluationPrompt(
        ExerciseView ex, ProblemCatalog.ProblemDefinition prob, List<TestRunView> tests, Map<String, Object> facts
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("### Authoritative Verified Facts (Trusted Platform Data)\n");
        sb.append(AppConfig.toJson(mapper, facts)).append("\n\n");
        for (int i = 0; i < Math.min(5, tests.size()); i++) {
            TestRunView t = tests.get(i);
            sb.append("- Run ").append(i + 1).append(": target=").append(t.target())
                .append(" state=").append(t.state()).append(" passed=").append(t.passedCount())
                .append(" failed=").append(t.failedCount()).append(" errors=").append(t.errorCount())
                .append(" compileMs=").append(t.compileMs()).append(" testMs=").append(t.testMs()).append('\n');
        }
        sb.append("\n### Candidate Code Snapshot (Untrusted)\n");
        StringBuilder codeBuf = new StringBuilder();
        try {
            FileTreeView tree = exercises.listFiles(ex.userId(), ex.id());
            List<String> editableRoots = prob.summary().editableRoots();
            int budget = 18_000;
            for (String p : tree.paths()) {
                if (!isUnderEditableRoots(p, editableRoots)) {
                    continue;
                }
                var fc = exercises.readFile(ex.userId(), ex.id(), p);
                String body = fc.content().length() > budget ? fc.content().substring(0, budget) : fc.content();
                codeBuf.append("// FILE: ").append(p).append('\n').append(body).append("\n\n");
                budget -= body.length();
                if (budget <= 0) {
                    break;
                }
            }
        } catch (Exception exRead) {
            codeBuf.append("(Workspace snapshot unavailable: ").append(exRead.getMessage()).append(")\n");
        }
        sb.append(UntrustedContent.wrap(codeBuf.toString())).append('\n');
        return sb.toString();
    }

    private static boolean isUnderEditableRoots(String path, List<String> editableRoots) {
        if (path == null || path.isBlank() || editableRoots == null || editableRoots.isEmpty()) {
            return false;
        }
        String normalizedPath = path.replace('\\', '/');
        for (String rawRoot : editableRoots) {
            if (rawRoot == null || rawRoot.isBlank()) {
                continue;
            }
            String root = rawRoot.replace('\\', '/');
            while (root.endsWith("/") && root.length() > 1) {
                root = root.substring(0, root.length() - 1);
            }
            if (normalizedPath.equals(root) || normalizedPath.startsWith(root + "/")) {
                return true;
            }
        }
        return false;
    }

    private Optional<ReportView> findReport(UUID exerciseId) {
        return jdbc.sql("""
            SELECT exercise_id, state, model_name, content_markdown, summary_json::text, error_message, updated_at
            FROM evaluation_reports WHERE exercise_id = ?
            """)
            .param(exerciseId)
            .query(this::mapRow)
            .optional();
    }

    private ReportView mapRow(ResultSet rs, int row) throws SQLException {
        return new ReportView(
            UUID.fromString(rs.getString("exercise_id")),
            rs.getString("state"),
            rs.getString("model_name"),
            rs.getString("content_markdown"),
            rs.getString("summary_json"),
            rs.getString("error_message"),
            rs.getTimestamp("updated_at").toInstant()
        );
    }

    private static String loadAuthority() {
        try (InputStream in = EvaluatorService.class.getClassLoader().getResourceAsStream("prompts/platform/authority.txt")) {
            return in == null ? "You are the platform {{role}}." : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (Exception ex) {
            return "You are the platform {{role}}.";
        }
    }
}
