package ai.codecraft.sandbox;

import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.sandbox.v1.ApplyBatchRequest;
import ai.codecraft.sandbox.v1.ApplyBatchResponse;
import ai.codecraft.sandbox.v1.CreateWorkspaceRequest;
import ai.codecraft.sandbox.v1.ExecutionEvent;
import ai.codecraft.sandbox.v1.FileChange;
import ai.codecraft.sandbox.v1.GrepRequest;
import ai.codecraft.sandbox.v1.GrepResponse;
import ai.codecraft.sandbox.v1.HistoryRequest;
import ai.codecraft.sandbox.v1.HistoryResponse;
import ai.codecraft.sandbox.v1.ReadFileRequest;
import ai.codecraft.sandbox.v1.ReadFileResponse;
import ai.codecraft.sandbox.v1.RestoreRequest;
import ai.codecraft.sandbox.v1.RunCommandRequest;
import ai.codecraft.sandbox.v1.RunTestRequest;
import ai.codecraft.sandbox.v1.StopExecutionRequest;
import ai.codecraft.sandbox.v1.TerminalClientFrame;
import ai.codecraft.sandbox.v1.TerminalServerFrame;
import ai.codecraft.sandbox.v1.WorkspaceRef;
import ai.codecraft.sandbox.v1.WorkspaceSnapshot;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;

/** Clean gRPC facade over SandboxRouter with uniform error mapping. */
@Service
public class SandboxGateway {
    private final SandboxRouter router;

    public SandboxGateway(SandboxRouter router) {
        this.router = router;
    }

    public String pickNodeId() {
        return router.pickNodeId();
    }

    public WorkspaceSnapshot createWorkspace(String nodeId, String exerciseId, String problemId) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(15, TimeUnit.SECONDS)
            .createWorkspace(CreateWorkspaceRequest.newBuilder()
                .setExerciseId(exerciseId)
                .setProblemId(problemId)
                .build()));
    }

    public void deleteWorkspace(String nodeId, String exerciseId) {
        call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(10, TimeUnit.SECONDS)
            .deleteWorkspace(WorkspaceRef.newBuilder().setExerciseId(exerciseId).build()));
    }

    public WorkspaceSnapshot getWorkspace(String nodeId, String exerciseId) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(10, TimeUnit.SECONDS)
            .getWorkspace(WorkspaceRef.newBuilder().setExerciseId(exerciseId).build()));
    }

    public ReadFileResponse readFile(String nodeId, String exerciseId, String path) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(10, TimeUnit.SECONDS)
            .readFile(ReadFileRequest.newBuilder().setExerciseId(exerciseId).setPath(path).build()));
    }

    public GrepResponse grep(String nodeId, String exerciseId, String pattern, String pathPrefix,
                             boolean isRegex, int contextLines, int limit) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(10, TimeUnit.SECONDS)
            .grepWorkspace(GrepRequest.newBuilder()
                .setExerciseId(exerciseId)
                .setPattern(pattern)
                .setPathPrefix(pathPrefix == null ? "" : pathPrefix)
                .setIsRegex(isRegex)
                .setContextLines(Math.max(0, contextLines))
                .setLimit(limit <= 0 ? 100 : limit)
                .build()));
    }

    public ApplyBatchResponse applyBatch(String nodeId, String exerciseId, long expectedRev, long fenceEpoch,
                                         String commitMessage, List<FileChange> changes) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(15, TimeUnit.SECONDS)
            .applyBatch(ApplyBatchRequest.newBuilder()
                .setExerciseId(exerciseId)
                .setExpectedRevision(Math.max(0L, expectedRev))
                .setFenceEpoch(Math.max(0L, fenceEpoch))
                .setCommitMessage(commitMessage == null ? "" : commitMessage)
                .addAllChanges(changes)
                .build()));
    }

    public HistoryResponse history(String nodeId, String exerciseId, int limit, String commitHash) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(15, TimeUnit.SECONDS)
            .history(HistoryRequest.newBuilder()
                .setExerciseId(exerciseId)
                .setLimit(limit <= 0 ? 30 : limit)
                .setCommitHash(commitHash == null ? "" : commitHash)
                .build()));
    }

    public ApplyBatchResponse restoreRevision(String nodeId, String exerciseId, long expectedRev, long fenceEpoch,
                                              String commitHash, String mode) {
        return call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(15, TimeUnit.SECONDS)
            .restoreRevision(RestoreRequest.newBuilder()
                .setExerciseId(exerciseId)
                .setExpectedRevision(Math.max(0L, expectedRev))
                .setFenceEpoch(Math.max(0L, fenceEpoch))
                .setCommitHash(commitHash == null ? "" : commitHash)
                .setMode(mode == null ? "ROLLBACK" : mode)
                .build()));
    }

    public void runTest(String nodeId, RunTestRequest req, Consumer<ExecutionEvent> onEvent) {
        call(nodeId, () -> {
            Iterator<ExecutionEvent> it = router.blocking(nodeId)
                .withDeadlineAfter(120, TimeUnit.SECONDS)
                .runTest(req);
            while (it.hasNext()) {
                onEvent.accept(it.next());
            }
            return null;
        });
    }

    public void runCommand(String nodeId, RunCommandRequest req, Consumer<ExecutionEvent> onEvent) {
        call(nodeId, () -> {
            Iterator<ExecutionEvent> it = router.blocking(nodeId)
                .withDeadlineAfter(150, TimeUnit.SECONDS)
                .runCommand(req);
            while (it.hasNext()) {
                onEvent.accept(it.next());
            }
            return null;
        });
    }

    public void stopExecution(String nodeId, String exerciseId, String executionId) {
        call(nodeId, () -> router.blocking(nodeId)
            .withDeadlineAfter(5, TimeUnit.SECONDS)
            .stopExecution(StopExecutionRequest.newBuilder()
                .setExerciseId(exerciseId)
                .setExecutionId(executionId)
                .build()));
    }

    public StreamObserver<TerminalClientFrame> attachTerminal(
        String nodeId,
        StreamObserver<TerminalServerFrame> responseObserver
    ) {
        return router.async(nodeId).attachTerminal(responseObserver);
    }

    private <T> T call(String nodeId, java.util.function.Supplier<T> fn) {
        try {
            return fn.get();
        } catch (StatusRuntimeException ex) {
            throw translate(nodeId, ex);
        }
    }

    public static BusinessException translate(StatusRuntimeException ex) {
        return translate(null, ex);
    }

    public static BusinessException translate(String nodeId, StatusRuntimeException ex) {
        Status.Code code = ex.getStatus().getCode();
        String desc = ex.getStatus().getDescription();
        String msg = desc == null || desc.isBlank() ? ex.getMessage() : desc;
        if (code == Status.Code.FAILED_PRECONDITION) {
            if (msg.contains("REVISION_CONFLICT")) {
                return new BusinessException(ErrorCode.REVISION_CONFLICT, msg);
            }
            if (msg.contains("STALE_FENCE")) {
                return new BusinessException(ErrorCode.STALE_CONTROL, msg);
            }
            return new BusinessException(ErrorCode.CONFLICT, msg);
        }
        String nodePrefix = (nodeId == null || nodeId.isBlank()) ? "" : "Sandbox node '" + nodeId + "': ";
        return switch (code) {
            case NOT_FOUND -> new BusinessException(ErrorCode.NOT_FOUND, msg);
            case PERMISSION_DENIED -> new BusinessException(ErrorCode.FORBIDDEN, msg);
            case INVALID_ARGUMENT -> new BusinessException(ErrorCode.BAD_REQUEST, msg);
            case RESOURCE_EXHAUSTED -> new BusinessException(ErrorCode.RATE_LIMITED, msg);
            default -> new BusinessException(ErrorCode.SANDBOX_ERROR,
                nodePrefix.isEmpty() ? "Sandbox error: " + msg : nodePrefix + msg);
        };
    }
}
