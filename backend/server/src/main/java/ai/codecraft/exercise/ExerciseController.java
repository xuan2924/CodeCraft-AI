package ai.codecraft.exercise;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.exercise.ExerciseDtos.CommandRunView;
import ai.codecraft.exercise.ExerciseDtos.ControlLeaseView;
import ai.codecraft.exercise.ExerciseDtos.CreateExerciseRequest;
import ai.codecraft.exercise.ExerciseDtos.ExerciseSnapshotView;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileContentView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseDtos.GrepResponseView;
import ai.codecraft.exercise.ExerciseDtos.HistoryView;
import ai.codecraft.exercise.ExerciseDtos.RestoreRevisionRequest;
import ai.codecraft.exercise.ExerciseDtos.RunCommandRequestBody;
import ai.codecraft.exercise.ExerciseDtos.RunTestRequestBody;
import ai.codecraft.exercise.ExerciseDtos.SaveBatchRequest;
import ai.codecraft.exercise.ExerciseDtos.SaveFileRequest;
import ai.codecraft.exercise.ExerciseDtos.TakeoverControlRequest;
import ai.codecraft.exercise.ExerciseDtos.TestRunView;
import ai.codecraft.exercise.ExerciseDtos.UpdateSettingsRequest;
import ai.codecraft.redis.SseHub;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class ExerciseController {
    public static final String CONTROL_HEADER = "X-Control-Token";

    private final ProblemCatalog problems;
    private final ExerciseService service;
    private final SseHub sseHub;

    public ExerciseController(ProblemCatalog problems, ExerciseService service, SseHub sseHub) {
        this.problems = problems;
        this.service = service;
        this.sseHub = sseHub;
    }

    @GetMapping("/api/problems")
    public ApiResponse<List<ProblemCatalog.ProblemSummary>> listProblems() {
        return ApiResponse.ok(problems.list());
    }

    @GetMapping("/api/exercises")
    public ApiResponse<List<ExerciseView>> list(HttpServletRequest req) {
        return ApiResponse.ok(service.list(AuthInterceptor.current(req)));
    }

    @PostMapping("/api/exercises")
    public ApiResponse<ExerciseView> create(@RequestBody CreateExerciseRequest body, HttpServletRequest req) {
        return ApiResponse.ok(service.create(AuthInterceptor.current(req), body));
    }

    @GetMapping("/api/exercises/{id}/snapshot")
    public ApiResponse<ExerciseSnapshotView> snapshot(@PathVariable UUID id, HttpServletRequest req) {
        return ApiResponse.ok(service.getSnapshot(AuthInterceptor.current(req), id));
    }

    @DeleteMapping("/api/exercises/{id}")
    public ApiResponse<Void> delete(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        service.delete(AuthInterceptor.current(req), id, controlToken);
        return ApiResponse.ok();
    }

    @PutMapping("/api/exercises/{id}/settings")
    public ApiResponse<ExerciseView> updateSettings(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        @RequestBody UpdateSettingsRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.updateSettings(AuthInterceptor.current(req), id, controlToken, body));
    }

    @PostMapping("/api/exercises/{id}/control/acquire")
    public ApiResponse<ControlLeaseView> acquireControl(
        @PathVariable UUID id,
        @RequestBody(required = false) Map<String, String> body,
        HttpServletRequest req
    ) {
        String existing = body != null ? body.get("token") : null;
        return ApiResponse.ok(service.acquireControl(AuthInterceptor.current(req), id, existing));
    }

    @PostMapping("/api/exercises/{id}/control/takeover")
    public ApiResponse<ControlLeaseView> takeoverControl(
        @PathVariable UUID id,
        @RequestBody(required = false) TakeoverControlRequest body,
        HttpServletRequest req
    ) {
        Long expectedGeneration = body != null ? body.expectedGeneration() : null;
        return ApiResponse.ok(service.takeoverControl(AuthInterceptor.current(req), id, expectedGeneration));
    }

    @PostMapping("/api/exercises/{id}/start")
    public ApiResponse<ExerciseView> start(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.start(AuthInterceptor.current(req), id, controlToken));
    }

    @PostMapping("/api/exercises/{id}/advance-challenge")
    public ApiResponse<ExerciseView> advanceChallenge(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.advanceChallenge(AuthInterceptor.current(req), id, controlToken));
    }

    @PostMapping("/api/exercises/{id}/end")
    public ApiResponse<ExerciseView> end(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.end(AuthInterceptor.current(req), id, controlToken));
    }

    @GetMapping("/api/exercises/{id}/files")
    public ApiResponse<FileTreeView> listFiles(@PathVariable UUID id, HttpServletRequest req) {
        return ApiResponse.ok(service.listFiles(AuthInterceptor.current(req).userId(), id));
    }

    @GetMapping("/api/exercises/{id}/files/read")
    public ApiResponse<FileContentView> readFile(
        @PathVariable UUID id,
        @RequestParam String path,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.readFile(AuthInterceptor.current(req).userId(), id, path));
    }

    @PutMapping("/api/exercises/{id}/files/save")
    public ApiResponse<FileTreeView> saveFile(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        @RequestBody SaveFileRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.saveFile(AuthInterceptor.current(req), id, controlToken, body));
    }

    @PostMapping("/api/exercises/{id}/files/batch")
    public ApiResponse<FileTreeView> saveBatch(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        @RequestBody SaveBatchRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.saveBatch(AuthInterceptor.current(req), id, controlToken, body));
    }

    @GetMapping("/api/exercises/{id}/files/grep")
    public ApiResponse<GrepResponseView> grep(
        @PathVariable UUID id,
        @RequestParam String pattern,
        @RequestParam(required = false) String pathPrefix,
        @RequestParam(defaultValue = "false") boolean regex,
        @RequestParam(defaultValue = "0") int context,
        @RequestParam(defaultValue = "100") int limit,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.grep(AuthInterceptor.current(req).userId(), id, pattern, pathPrefix, regex, context, limit));
    }

    @GetMapping("/api/exercises/{id}/history")
    public ApiResponse<HistoryView> history(
        @PathVariable UUID id,
        @RequestParam(defaultValue = "30") int limit,
        @RequestParam(required = false) String commitHash,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.history(AuthInterceptor.current(req).userId(), id, limit, commitHash));
    }

    @PostMapping("/api/exercises/{id}/restore")
    public ApiResponse<FileTreeView> restore(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        @RequestBody RestoreRevisionRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.restore(AuthInterceptor.current(req), id, controlToken, body));
    }

    @PostMapping("/api/exercises/{id}/tests/run")
    public ApiResponse<TestRunView> runTest(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        @RequestBody(required = false) RunTestRequestBody body,
        HttpServletRequest req
    ) {
        long rev = body != null ? body.expectedRevision() : 0L;
        return ApiResponse.ok(service.startTestAsync(AuthInterceptor.current(req), id, controlToken, rev));
    }

    @PostMapping("/api/exercises/{id}/commands/run")
    public ApiResponse<CommandRunView> runCommand(
        @PathVariable UUID id,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        @RequestBody RunCommandRequestBody body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(service.startCommandAsync(
            AuthInterceptor.current(req), id, controlToken, body.command(), body.directory()));
    }

    @PostMapping("/api/exercises/{id}/executions/{execId}/stop")
    public ApiResponse<Void> stopExecution(
        @PathVariable UUID id,
        @PathVariable String execId,
        @RequestHeader(value = CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        service.stopExecution(AuthInterceptor.current(req), id, controlToken, execId);
        return ApiResponse.ok();
    }

    @GetMapping(value = "/api/exercises/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable UUID id, HttpServletRequest req) {
        UserSession user = AuthInterceptor.current(req);
        service.requireOwned(user.userId(), id);
        return sseHub.register(id);
    }
}
