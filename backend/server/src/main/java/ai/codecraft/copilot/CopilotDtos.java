package ai.codecraft.copilot;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class CopilotDtos {
    private CopilotDtos() {}

    public record ToolCallRecord(String id, String name, String arguments) {}

    public record ConversationView(
        UUID id,
        UUID exerciseId,
        String title,
        String summaryText,
        int summaryThroughSeq,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record TaskView(
        UUID id,
        UUID exerciseId,
        UUID conversationId,
        UUID parentTaskId,
        String kind,
        String state,
        String prompt,
        String resultSummary,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt
    ) {}

    public record MessageView(
        UUID id,
        UUID conversationId,
        int seq,
        String role,
        String content,
        String thinking,
        List<ToolCallRecord> toolCalls,
        String toolCallId,
        String toolName,
        String providerProtocol,
        UUID subagentTaskId,
        Instant createdAt,
        String thinkingSignature
    ) {
        /** Convenience constructor for messages that carry no provider thinking signature. */
        public MessageView(
            UUID id,
            UUID conversationId,
            int seq,
            String role,
            String content,
            String thinking,
            List<ToolCallRecord> toolCalls,
            String toolCallId,
            String toolName,
            String providerProtocol,
            UUID subagentTaskId,
            Instant createdAt
        ) {
            this(id, conversationId, seq, role, content, thinking, toolCalls,
                toolCallId, toolName, providerProtocol, subagentTaskId, createdAt, null);
        }
    }

    public record FollowupView(UUID id, UUID conversationId, String prompt, String state, Instant createdAt) {}

    public record BtwMessageView(
        UUID id,
        UUID conversationId,
        String role,
        String content,
        String thinking,
        Instant createdAt
    ) {}

    public record PendingApprovalView(
        String approvalId,
        UUID conversationId,
        UUID taskId,
        String toolName,
        Map<String, Object> args
    ) {}

    public record ConversationDetailView(
        ConversationView conversation,
        List<MessageView> messages,
        List<TaskView> tasks,
        List<FollowupView> followups,
        List<BtwMessageView> btwMessages,
        PendingApprovalView pendingApproval
    ) {}

    public record CreateConversationRequest(String title) {}

    public record SendPromptRequest(String prompt) {}

    public record ApprovalDecisionRequest(String approvalId, boolean approved, String reason) {}
}
