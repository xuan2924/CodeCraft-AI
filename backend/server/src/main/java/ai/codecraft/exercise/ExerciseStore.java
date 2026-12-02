package ai.codecraft.exercise;

import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.UpdateSettingsRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Pure PostgreSQL persistence store for exercises.
 * Holds short @Transactional boundaries with zero gRPC or Redis calls inside transactions.
 */
@Repository
public class ExerciseStore {
    private static final String SELECT_COLUMNS = """
        SELECT id, user_id, problem_id, problem_title, sandbox_node_id, state, stage, revision,
               duration_seconds, started_at, ended_at, selected_model_id, approval_mode, created_at, updated_at
        """;

    private final JdbcClient jdbc;

    public ExerciseStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record TransitionResult(ExerciseView exercise, boolean changed) {}

    public List<ExerciseView> list(UUID userId) {
        return jdbc.sql(SELECT_COLUMNS + "FROM exercises WHERE user_id = ? ORDER BY created_at DESC LIMIT 50")
            .param(userId)
            .query(this::mapExercise)
            .list();
    }

    public ExerciseView requireOwned(UUID userId, UUID exerciseId) {
        return jdbc.sql(SELECT_COLUMNS + "FROM exercises WHERE id = ? AND user_id = ?")
            .params(exerciseId, userId)
            .query(this::mapExercise)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Exercise not found"));
    }

    public Optional<String> findStateForOwner(UUID userId, UUID exerciseId) {
        return jdbc.sql("SELECT state FROM exercises WHERE id = ? AND user_id = ?")
            .params(exerciseId, userId)
            .query(String.class)
            .optional();
    }

    public ExerciseView requireById(UUID exerciseId) {
        return jdbc.sql(SELECT_COLUMNS + "FROM exercises WHERE id = ?")
            .param(exerciseId)
            .query(this::mapExercise)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Exercise not found"));
    }

    public int countUnfinished(UUID userId) {
        Integer unfinished = jdbc.sql("SELECT count(*) FROM exercises WHERE user_id = ? AND state <> 'ENDED'")
            .param(userId)
            .query(Integer.class)
            .single();
        return unfinished == null ? 0 : unfinished;
    }

    public boolean hasPassedBase(UUID exerciseId) {
        Integer cnt = jdbc.sql("SELECT count(*) FROM test_runs WHERE exercise_id = ? AND target = 'BASE' AND state = 'PASSED'")
            .param(exerciseId)
            .query(Integer.class)
            .single();
        return cnt != null && cnt > 0;
    }

    public void updateRevision(UUID exerciseId, long revision) {
        jdbc.sql("UPDATE exercises SET revision = GREATEST(revision, ?), updated_at = now() WHERE id = ?")
            .params(revision, exerciseId)
            .update();
    }

    @Transactional
    public ExerciseView insertCreatedExercise(
        UUID exerciseId,
        UUID userId,
        String problemId,
        String problemTitle,
        String nodeId,
        long revision,
        int durationSeconds,
        UUID modelId,
        String approvalMode,
        int maxUnfinished
    ) {
        // Lock user row inside short transaction to serialize concurrent exercise creation per user
        jdbc.sql("SELECT id FROM users WHERE id = ? FOR UPDATE")
            .param(userId)
            .query(UUID.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "User not found"));

        if (countUnfinished(userId) >= maxUnfinished) {
            throw new BusinessException(ErrorCode.CONFLICT,
                "Maximum unfinished exercises limit reached (" + maxUnfinished + ")");
        }

        jdbc.sql("""
            INSERT INTO exercises
              (id, user_id, problem_id, problem_title, sandbox_node_id, state, stage, revision,
               duration_seconds, selected_model_id, approval_mode)
            VALUES (?, ?, ?, ?, ?, 'READY', 'BASE', ?, ?, ?, ?)
            """)
            .params(exerciseId, userId, problemId, problemTitle, nodeId,
                revision, durationSeconds, modelId, approvalMode)
            .update();
        return requireOwned(userId, exerciseId);
    }

    @Transactional
    public TransitionResult markActiveIfReady(UUID userId, UUID exerciseId) {
        ExerciseView ex = requireOwnedForUpdate(userId, exerciseId);
        if ("ENDED".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Ended exercise cannot be restarted");
        }
        if ("READY".equals(ex.state())) {
            jdbc.sql("UPDATE exercises SET state = 'ACTIVE', started_at = now(), updated_at = now() WHERE id = ?")
                .param(exerciseId)
                .update();
            return new TransitionResult(requireOwned(userId, exerciseId), true);
        }
        return new TransitionResult(ex, false);
    }

    @Transactional
    public TransitionResult advanceToChallenge(UUID userId, UUID exerciseId) {
        ExerciseView ex = requireOwnedForUpdate(userId, exerciseId);
        if (!"ACTIVE".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Exercise must be ACTIVE (current: " + ex.state() + ")");
        }
        if ("CHALLENGE".equals(ex.stage())) {
            return new TransitionResult(ex, false);
        }
        if (!hasPassedBase(exerciseId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Must pass BASE hidden tests before entering CHALLENGE stage");
        }
        jdbc.sql("UPDATE exercises SET stage = 'CHALLENGE', updated_at = now() WHERE id = ?")
            .param(exerciseId)
            .update();
        return new TransitionResult(requireOwned(userId, exerciseId), true);
    }

    @Transactional
    public TransitionResult markEndedAndQueueReport(UUID userId, UUID exerciseId) {
        ExerciseView ex = requireOwnedForUpdate(userId, exerciseId);
        if ("ENDED".equals(ex.state())) {
            return new TransitionResult(ex, false);
        }
        if (!"ACTIVE".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT,
                "Cannot end exercise before it has started (current: " + ex.state() + ")");
        }
        jdbc.sql("UPDATE exercises SET state = 'ENDED', ended_at = now(), updated_at = now() WHERE id = ?")
            .param(exerciseId)
            .update();
        jdbc.sql("""
            INSERT INTO evaluation_reports (exercise_id, state)
            VALUES (?, 'QUEUED')
            ON CONFLICT (exercise_id) DO UPDATE SET state = 'QUEUED', error_message = NULL, updated_at = now()
            """)
            .param(exerciseId)
            .update();
        return new TransitionResult(requireOwned(userId, exerciseId), true);
    }

    @Transactional
    public ExerciseView updateSettings(UUID userId, UUID exerciseId, UpdateSettingsRequest req) {
        ExerciseView ex = requireOwnedForUpdate(userId, exerciseId);
        if ("ENDED".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Ended exercise settings cannot be modified");
        }
        UUID modelId = req.selectedModelId() != null ? req.selectedModelId() : ex.selectedModelId();
        String mode = req.approvalMode() != null
            ? ("ASK".equalsIgnoreCase(req.approvalMode()) ? "ASK" : "AUTO")
            : ex.approvalMode();
        jdbc.sql("UPDATE exercises SET selected_model_id = ?, approval_mode = ?, updated_at = now() WHERE id = ?")
            .params(modelId, mode, exerciseId)
            .update();
        return requireOwned(userId, exerciseId);
    }

    @Transactional
    public ExerciseView deleteOwned(UUID userId, UUID exerciseId) {
        ExerciseView ex = requireOwnedForUpdate(userId, exerciseId);
        jdbc.sql("DELETE FROM exercises WHERE id = ? AND user_id = ?").params(exerciseId, userId).update();
        return ex;
    }

    private ExerciseView requireOwnedForUpdate(UUID userId, UUID exerciseId) {
        return jdbc.sql(SELECT_COLUMNS + "FROM exercises WHERE id = ? AND user_id = ? FOR UPDATE")
            .params(exerciseId, userId)
            .query(this::mapExercise)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Exercise not found"));
    }

    private ExerciseView mapExercise(ResultSet rs, int row) throws SQLException {
        return new ExerciseView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("user_id")),
            rs.getString("problem_id"),
            rs.getString("problem_title"),
            rs.getString("sandbox_node_id"),
            rs.getString("state"),
            rs.getString("stage"),
            rs.getLong("revision"),
            rs.getInt("duration_seconds"),
            toInstant(rs.getTimestamp("started_at")),
            toInstant(rs.getTimestamp("ended_at")),
            toUuid(rs.getString("selected_model_id")),
            rs.getString("approval_mode"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static UUID toUuid(String raw) {
        return raw == null || raw.isBlank() ? null : UUID.fromString(raw);
    }
}
