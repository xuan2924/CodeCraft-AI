package ai.codecraft.ai;

import ai.codecraft.ai.EvaluatorService.ReportView;
import ai.codecraft.ai.InterviewerService.InterviewerMessageView;
import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.exercise.ExerciseController;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AiController {
    private final InterviewerService interviewer;
    private final EvaluatorService evaluator;

    public AiController(InterviewerService interviewer, EvaluatorService evaluator) {
        this.interviewer = interviewer;
        this.evaluator = evaluator;
    }

    public record InterviewerAskRequest(String mode, Integer hintLevel, String content) {}

    @GetMapping("/api/exercises/{id}/interviewer/messages")
    public ApiResponse<List<InterviewerMessageView>> listInterviewer(@PathVariable UUID id, HttpServletRequest req) {
        return ApiResponse.ok(interviewer.listMessages(AuthInterceptor.current(req), id));
    }

    @PostMapping("/api/exercises/{id}/interviewer/messages")
    public ApiResponse<InterviewerMessageView> askInterviewer(
        @PathVariable UUID id,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody InterviewerAskRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(interviewer.ask(
            AuthInterceptor.current(req), id, controlToken, body.mode(), body.hintLevel(), body.content()));
    }

    @GetMapping("/api/exercises/{id}/report")
    public ApiResponse<ReportView> getReport(@PathVariable UUID id, HttpServletRequest req) {
        return ApiResponse.ok(evaluator.getReport(AuthInterceptor.current(req), id).orElse(null));
    }

    @PostMapping("/api/exercises/{id}/report/retry")
    public ApiResponse<ReportView> retryReport(
        @PathVariable UUID id,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(evaluator.retryReport(AuthInterceptor.current(req), id, controlToken));
    }
}
