package ai.codecraft.exercise;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ExerciseDtos {
    private ExerciseDtos() {}

    public record ExerciseView(
        UUID id,
        UUID userId,
        String problemId,
        String problemTitle,
        String sandboxNodeId,
        String state, // READY, ACTIVE, ENDED
        String stage, // BASE, CHALLENGE
        long revision,
        int durationSeconds,
        Instant startedAt,
        Instant endedAt,
        UUID selectedModelId,
        String approvalMode,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record CreateExerciseRequest(String problemId, UUID selectedModelId, String approvalMode) {}

    public record UpdateSettingsRequest(UUID selectedModelId, String approvalMode) {}

    public record TakeoverControlRequest(Long expectedGeneration) {}

    public record ControlLeaseView(String status, String token, long generation) {}

    public record FileTreeView(long revision, List<String> paths, Map<String, String> hashes, List<String> editableRoots) {}

    public record FileContentView(String path, String content, String sha256, long revision) {}

    public record SaveFileRequest(String path, String content, long expectedRevision, String commitMessage) {}

    public record BatchChangeItem(String path, String kind, String content) {}

    public record SaveBatchRequest(long expectedRevision, String commitMessage, List<BatchChangeItem> changes) {}

    public record GrepResponseView(long revision, List<String> lines, boolean truncated) {}

    public record HistoryEntryView(String commitHash, long revision, String message, long timestampUnixMillis) {}

    public record HistoryView(long currentRevision, List<HistoryEntryView> entries, String diff) {}

    public record RestoreRevisionRequest(long expectedRevision, String commitHash, String mode) {}

    public record RunTestRequestBody(long expectedRevision) {}

    public record RunCommandRequestBody(String command, String directory) {}

    public record CompileErrorView(String file, int line, int column, String message) {}

    public record TestCaseView(String name, String status, String message, long durationMs) {}

    public record TestRunView(
        UUID id,
        String target,
        long revision,
        String state,
        int passedCount,
        int failedCount,
        int errorCount,
        int skippedCount,
        long compileMs,
        long testMs,
        List<CompileErrorView> compileErrors,
        List<TestCaseView> cases,
        String output,
        Instant startedAt,
        Instant finishedAt
    ) {}

    public record CommandRunView(
        UUID id,
        String source,
        String command,
        String directory,
        String state,
        Integer exitCode,
        long baseRevision,
        Long resultRevision,
        List<String> changedPaths,
        String output,
        Instant startedAt,
        Instant finishedAt
    ) {}

    public record ExerciseSnapshotView(
        ExerciseView exercise,
        String baseReadme,
        String challengeReadme,
        List<String> editableRoots,
        FileTreeView files,
        List<TestRunView> recentTests,
        List<CommandRunView> recentCommands,
        long controlGeneration,
        boolean basePassed,
        String reportState
    ) {}
}
