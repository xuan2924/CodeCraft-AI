package ai.codecraft.ai;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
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
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Streaming platform Interviewer (CLARIFY / HINT / DEFENSE) with <untrusted_content> prompt injection boundary. */
@Service
public class InterviewerService {
    public static final int MAX_STREAM_CHARS = EvaluatorService.MAX_STREAM_CHARS;
    public static final int MAX_HISTORY_CHARS = 48_000;
    private static final Logger LOG = LoggerFactory.getLogger(InterviewerService.class);
    private final JdbcClient jdbc;
    private final ExerciseService exercises;
    private final ProblemCatalog problems;
    private final ModelConfigService modelConfigs;
    private final ModelGateway gateway;
    private final RedisStateService redis;
    private final SseHub sseHub;
    private final ExecutorService virtualExecutor;
    private final String authorityPrompt;

    public InterviewerService(
        JdbcClient jdbc,
        ExerciseService exercises,
        ProblemCatalog problems,
        ModelConfigService modelConfigs,
        ModelGateway gateway,
        RedisStateService redis,
        SseHub sseHub,
        ExecutorService virtualExecutor
    ) {
        this.jdbc = jdbc;
        this.exercises = exercises;
        this.problems = problems;
        this.modelConfigs = modelConfigs;
        this.gateway = gateway;
        this.redis = redis;
        this.sseHub = sseHub;
        this.virtualExecutor = virtualExecutor;
        this.authorityPrompt = EvaluatorService.loadAuthority("INTERVIEWER");
    }

    public record InterviewerMessageView(
        UUID id,
        UUID exerciseId,
        String mode,
        Integer hintLevel,
        String role,
        String content,
        Instant createdAt
    ) {}

    public List<InterviewerMessageView> listMessages(UserSession user, UUID exerciseId) {
        exercises.requireOwned(user.userId(), exerciseId);
        return listInternal(exerciseId);
    }

    public InterviewerMessageView ask(
        UserSession user, UUID exerciseId, String controlToken, String modeRaw, Integer hintLevel, String content
    ) {
        if (content == null || content.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "message content is required");
        }
        redis.checkRateLimit("interviewer", user.userId().toString(), 20, 0.5);
        ExerciseView ex = exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        String mode = normalizeMode(modeRaw);
        Integer level = "HINT".equals(mode) ? Math.max(1, Math.min(3, hintLevel == null ? 1 : hintLevel)) : null;

        ModelTarget target = modelConfigs.resolvePlatformRole("INTERVIEWER");
        InterviewerMessageView userMsg = insert(exerciseId, mode, level, "USER", content.trim());
        sseHub.broadcast(exerciseId, "interviewer_message", userMsg);

        virtualExecutor.execute(() -> {
            try {
                ProblemCatalog.ProblemDefinition prob = problems.require(ex.problemId());
                List<TestRunView> recentTests = exercises.listTestRuns(exerciseId, 3);
                List<ChatMessage> wire = new ArrayList<>();
                wire.add(SystemMessage.from(buildSystemPrompt(ex, prob, mode, level, recentTests)));

                for (InterviewerMessageView m : listInternal(exerciseId)) {
                    if ("USER".equals(m.role())) {
                        wire.add(UserMessage.from(UntrustedContent.wrap(
                            EvaluatorService.truncate(m.content(), MAX_HISTORY_CHARS))));
                    } else {
                        wire.add(AiMessage.from(EvaluatorService.truncate(m.content(), MAX_HISTORY_CHARS)));
                    }
                }

                StringBuilder buf = new StringBuilder();
                ChatResult res = gateway.streamChat(user.userId(), exerciseId, "INTERVIEWER", target, wire, List.of(), null,
                    new StreamCallbacks(
                        delta -> {
                            EvaluatorService.appendBounded(buf, delta, MAX_STREAM_CHARS);
                            sseHub.broadcast(exerciseId, "interviewer_delta", Map.of("mode", mode, "delta", delta));
                        },
                        think -> { },
                        tool -> { }
                    ));
                String replyText = res.aiMessage() != null && res.aiMessage().text() != null
                    ? EvaluatorService.truncate(res.aiMessage().text(), MAX_STREAM_CHARS)
                    : buf.toString();
                InterviewerMessageView aiMsg = insert(exerciseId, mode, level, "ASSISTANT", replyText);
                sseHub.broadcast(exerciseId, "interviewer_done", aiMsg);
            } catch (Exception exErr) {
                LOG.error("Interviewer reply failed for exercise {}", exerciseId, exErr);
                sseHub.broadcast(exerciseId, "interviewer_error", Map.of(
                    "error", EvaluatorService.safeClientError(exErr, "Interviewer failed")));
            }
        });
        return userMsg;
    }

    private String buildSystemPrompt(
        ExerciseView ex, ProblemCatalog.ProblemDefinition prob, String mode, Integer hintLevel, List<TestRunView> tests
    ) {
        StringBuilder sb = new StringBuilder(authorityPrompt);
        sb.append("\n\nMode: ").append(mode);
        if ("HINT".equals(mode)) {
            sb.append(" (level ").append(hintLevel).append("/3: 1=gentle direction, 2=key edge case/invariant, 3=concrete algorithm outline without dumping full solution)");
        } else if ("CLARIFY".equals(mode)) {
            sb.append(" (answer specification ambiguities concisely without revealing hidden test inputs)");
        } else {
            sb.append(" (conduct concise technical defense questioning trade-offs, edge cases, complexity, and concurrency)");
        }
        sb.append("\nExercise: ").append(prob.summary().title())
            .append(" | state=").append(ex.state()).append(" | stage=").append(ex.stage());
        sb.append("\n\nPublished Requirements:\n").append(prob.baseReadme());
        if ("CHALLENGE".equals(ex.stage()) && !prob.challengeReadme().isBlank()) {
            sb.append("\n\nPublished Challenge Requirements:\n").append(prob.challengeReadme());
        }
        if (!tests.isEmpty()) {
            TestRunView latest = tests.getFirst();
            sb.append("\n\nAuthoritative Latest Test Fact: target=").append(latest.target())
                .append(" state=").append(latest.state())
                .append(" passed=").append(latest.passedCount())
                .append(" failed=").append(latest.failedCount())
                .append(" errors=").append(latest.errorCount());
        } else {
            sb.append("\n\nAuthoritative Latest Test Fact: no hidden tests have been run yet.");
        }
        return sb.toString();
    }

    private List<InterviewerMessageView> listInternal(UUID exerciseId) {
        List<InterviewerMessageView> recent = jdbc.sql("""
            SELECT id, exercise_id, mode, hint_level, role, content, created_at
            FROM (
                SELECT id, exercise_id, mode, hint_level, role, content, created_at
                FROM interviewer_messages
                WHERE exercise_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT 80
            ) recent
            ORDER BY created_at ASC, id ASC
            """)
            .param(exerciseId)
            .query(this::mapRow)
            .list();
        return trimToCharBudget(recent, MAX_HISTORY_CHARS);
    }

    private static List<InterviewerMessageView> trimToCharBudget(List<InterviewerMessageView> orderedAsc, int maxChars) {
        if (orderedAsc.isEmpty()) {
            return orderedAsc;
        }
        int used = 0;
        int startIdx = orderedAsc.size();
        for (int i = orderedAsc.size() - 1; i >= 0; i--) {
            String content = orderedAsc.get(i).content();
            int len = content == null ? 0 : content.length();
            if (startIdx < orderedAsc.size() && used + len > maxChars) {
                break;
            }
            used += len;
            startIdx = i;
        }
        return startIdx == 0 ? orderedAsc : List.copyOf(orderedAsc.subList(startIdx, orderedAsc.size()));
    }

    private InterviewerMessageView insert(UUID exerciseId, String mode, Integer hintLevel, String role, String content) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO interviewer_messages (id, exercise_id, mode, hint_level, role, content)
            VALUES (?, ?, ?, ?, ?, ?)
            """)
            .params(id, exerciseId, mode, hintLevel, role, content)
            .update();
        return jdbc.sql("""
            SELECT id, exercise_id, mode, hint_level, role, content, created_at
            FROM interviewer_messages WHERE id = ?
            """)
            .param(id)
            .query(this::mapRow)
            .single();
    }

    private InterviewerMessageView mapRow(ResultSet rs, int row) throws SQLException {
        return new InterviewerMessageView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("exercise_id")),
            rs.getString("mode"),
            (Integer) rs.getObject("hint_level"),
            rs.getString("role"),
            rs.getString("content"),
            rs.getTimestamp("created_at").toInstant()
        );
    }

    private static String normalizeMode(String raw) {
        if ("HINT".equalsIgnoreCase(raw)) {
            return "HINT";
        }
        if ("DEFENSE".equalsIgnoreCase(raw)) {
            return "DEFENSE";
        }
        return "CLARIFY";
    }
}
