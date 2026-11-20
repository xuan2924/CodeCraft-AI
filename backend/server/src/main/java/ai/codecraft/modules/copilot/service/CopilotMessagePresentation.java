package ai.codecraft.modules.copilot.service;

import ai.codecraft.modules.copilot.model.dto.CopilotMessageResponse;
import ai.codecraft.modules.copilot.model.entity.CopilotMessageEntity;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;

/** Display projection only: original protocol messages remain unchanged for subsequent requests. */
public final class CopilotMessagePresentation {
    private CopilotMessagePresentation() {}

    public static CopilotMessageResponse from(CopilotMessageEntity value) {
        var message = ChatMessageDeserializer.messageFromJson(value.payload());
        String text;
        String thinking = "";
        List<CopilotMessageResponse.ToolCall> calls = List.of();
        CopilotMessageResponse.ToolResult receipt = null;
        if (message instanceof UserMessage user) text = user.singleText();
        else if (message instanceof AiMessage assistant) {
            text = assistant.text() == null ? "" : assistant.text();
            if (assistant.hasToolExecutionRequests()) calls = assistant.toolExecutionRequests().stream()
                .map(call -> new CopilotMessageResponse.ToolCall(call.id(), call.name(), call.arguments())).toList();
            thinking = assistant.thinking() == null ? "" : assistant.thinking();
        } else if (message instanceof ToolExecutionResultMessage result) {
            text = "";
            receipt = new CopilotMessageResponse.ToolResult(result.id(), result.toolName(), result.text());
        } else throw new IllegalStateException("Unsupported stored message");
        return new CopilotMessageResponse(Long.toString(value.sequence()), value.id(), value.taskId(), value.kind(), text, thinking, calls, receipt);
    }
}
