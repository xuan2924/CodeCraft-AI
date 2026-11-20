package ai.codecraft.modules.copilot.model.dto;

import java.util.List;

public record CopilotMessageResponse(String sequence, String id, String taskId, String kind, String text, String thinking,
    List<ToolCall> toolCalls, ToolResult toolResult) {
    public record ToolCall(String callId, String name, String arguments) {}
    public record ToolResult(String callId, String toolName, String body) {}
    public CopilotMessageResponse(String sequence, String id, String taskId, String kind, String text, String thinking) {
        this(sequence, id, taskId, kind, text, thinking, List.of(), null);
    }
}
