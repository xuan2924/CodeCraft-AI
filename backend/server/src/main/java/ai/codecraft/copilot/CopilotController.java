package ai.codecraft.copilot;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.copilot.CopilotDtos.ApprovalDecisionRequest;
import ai.codecraft.copilot.CopilotDtos.BtwMessageView;
import ai.codecraft.copilot.CopilotDtos.ConversationDetailView;
import ai.codecraft.copilot.CopilotDtos.ConversationView;
import ai.codecraft.copilot.CopilotDtos.CreateConversationRequest;
import ai.codecraft.copilot.CopilotDtos.FollowupView;
import ai.codecraft.copilot.CopilotDtos.SendPromptRequest;
import ai.codecraft.copilot.CopilotDtos.TaskView;
import ai.codecraft.exercise.ExerciseController;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/exercises/{exerciseId}/copilot")
public class CopilotController {
    private final CopilotAgentLoop agent;

    public CopilotController(CopilotAgentLoop agent) {
        this.agent = agent;
    }

    @GetMapping("/conversations")
    public ApiResponse<List<ConversationView>> listConversations(@PathVariable UUID exerciseId, HttpServletRequest req) {
        return ApiResponse.ok(agent.listConversations(AuthInterceptor.current(req), exerciseId));
    }

    @PostMapping("/conversations")
    public ApiResponse<ConversationView> createConversation(
        @PathVariable UUID exerciseId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody(required = false) CreateConversationRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(agent.createConversation(
            AuthInterceptor.current(req), exerciseId, controlToken, body == null ? null : body.title()));
    }

    @GetMapping("/conversations/{convId}")
    public ApiResponse<ConversationDetailView> detail(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(agent.getDetail(AuthInterceptor.current(req), exerciseId, convId));
    }

    @PostMapping("/conversations/{convId}/send")
    public ApiResponse<TaskView> send(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody SendPromptRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(agent.send(
            AuthInterceptor.current(req), exerciseId, convId, controlToken, body.prompt()));
    }

    @PostMapping("/conversations/{convId}/steer")
    public ApiResponse<Void> steer(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody SendPromptRequest body,
        HttpServletRequest req
    ) {
        agent.steer(AuthInterceptor.current(req), exerciseId, convId, controlToken, body.prompt());
        return ApiResponse.ok();
    }

    @PostMapping("/conversations/{convId}/stop")
    public ApiResponse<Void> stop(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        agent.stop(AuthInterceptor.current(req), exerciseId, convId, controlToken);
        return ApiResponse.ok();
    }

    @PostMapping("/conversations/{convId}/followups")
    public ApiResponse<FollowupView> addFollowup(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody SendPromptRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(agent.addFollowup(
            AuthInterceptor.current(req), exerciseId, convId, controlToken, body.prompt()));
    }

    @DeleteMapping("/conversations/{convId}/followups/{followupId}")
    public ApiResponse<Void> cancelFollowup(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        @PathVariable UUID followupId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        HttpServletRequest req
    ) {
        agent.cancelFollowup(AuthInterceptor.current(req), exerciseId, convId, followupId, controlToken);
        return ApiResponse.ok();
    }

    @PostMapping("/approvals")
    public ApiResponse<Void> decideApproval(
        @PathVariable UUID exerciseId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody ApprovalDecisionRequest body,
        HttpServletRequest req
    ) {
        agent.decideApproval(AuthInterceptor.current(req), exerciseId, controlToken, body);
        return ApiResponse.ok();
    }

    @PostMapping("/conversations/{convId}/btw")
    public ApiResponse<BtwMessageView> btw(
        @PathVariable UUID exerciseId,
        @PathVariable UUID convId,
        @RequestHeader(value = ExerciseController.CONTROL_HEADER, required = false) String controlToken,
        @RequestBody(required = false) SendPromptRequest body,
        HttpServletRequest req
    ) {
        return ApiResponse.ok(agent.askBtw(
            AuthInterceptor.current(req), exerciseId, convId, controlToken, body == null ? null : body.prompt()));
    }
}
