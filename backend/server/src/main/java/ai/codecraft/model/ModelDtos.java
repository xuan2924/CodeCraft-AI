package ai.codecraft.model;

import dev.langchain4j.data.message.AiMessage;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

public final class ModelDtos {
    private ModelDtos() {}

    public enum ModelProtocol {
        OPENAI_CHAT,
        OPENAI_RESPONSES,
        ANTHROPIC
    }

    public record ModelConfigView(
        UUID id,
        String scope,
        String roleBinding,
        String name,
        String preset,
        ModelProtocol protocol,
        String baseUrl,
        String modelId,
        String apiKeyMasked,
        int contextWindow,
        int maxOutputTokens,
        String thinkingMode,
        String reasoningEffort,
        Integer thinkingBudgetTokens,
        Double temperature,
        Instant updatedAt
    ) {}

    public record ModelConfigRequest(
        String name,
        String preset,
        ModelProtocol protocol,
        String baseUrl,
        String modelId,
        String apiKey,
        Integer contextWindow,
        Integer maxOutputTokens,
        String thinkingMode,
        String reasoningEffort,
        Integer thinkingBudgetTokens,
        Double temperature,
        String roleBinding
    ) {
        @Override
        public String toString() {
            return "ModelConfigRequest[name=" + name
                + ", preset=" + preset
                + ", protocol=" + protocol
                + ", baseUrl=" + baseUrl
                + ", modelId=" + modelId
                + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : SecretCipher.mask(apiKey))
                + ", contextWindow=" + contextWindow
                + ", maxOutputTokens=" + maxOutputTokens
                + ", thinkingMode=" + thinkingMode
                + ", reasoningEffort=" + reasoningEffort
                + ", thinkingBudgetTokens=" + thinkingBudgetTokens
                + ", temperature=" + temperature
                + ", roleBinding=" + roleBinding
                + "]";
        }
    }

    public record ModelTarget(
        UUID configId,
        UUID ownerUserId,
        String scope,
        String name,
        String preset,
        ModelProtocol protocol,
        String baseUrl,
        String modelId,
        String apiKey,
        int contextWindow,
        int maxOutputTokens,
        boolean thinkingEnabled,
        String reasoningEffort,
        Integer thinkingBudgetTokens,
        Double temperature
    ) {
        public boolean isPlatform() {
            return "PLATFORM".equalsIgnoreCase(scope) || ownerUserId == null;
        }

        @Override
        public String toString() {
            return "ModelTarget[id=" + configId + ", scope=" + scope + ", model=" + modelId + ", protocol=" + protocol + "]";
        }
    }

    public record StreamCallbacks(
        Consumer<String> onTextDelta,
        Consumer<String> onThinkingDelta,
        Consumer<String> onToolDelta
    ) {
        public static StreamCallbacks noop() {
            return new StreamCallbacks(s -> {}, s -> {}, s -> {});
        }
    }

    public record ChatResult(
        AiMessage aiMessage,
        int inputTokens,
        int cachedTokens,
        int outputTokens,
        long ttftMs,
        long totalMs
    ) {}

    public record TestConnectionResult(boolean ok, long latencyMs, String modelId, String preview, String error) {}

    /** Result of a synchronous save: the persisted configuration plus its immediate connectivity probe. */
    public record ModelSaveResult(ModelConfigView config, TestConnectionResult probe) {}

    public record UsageSummary(long totalCalls, long inputTokens, long cachedTokens, long outputTokens) {}
}
