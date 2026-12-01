package ai.codecraft.common;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("codecraft")
public record AppProperties(
    String publicOrigin,
    String problemsDir,
    String encryptionKey,
    boolean allowLocalModelUrls,
    String bootstrapAdminUsername,
    String bootstrapAdminPassword,
    Sandbox sandbox,
    Proxy proxy,
    Llm llm,
    Copilot copilot
) {
    public record Sandbox(String nodes, String rpcKey) {}

    public record Proxy(Duration tokenTtl, String hmacSecret) {}

    public record Llm(Duration connectTimeout, Duration readTimeout, int maxConcurrent) {}

    public record Copilot(int maxSteps, int subagentMaxSteps, String webApiKey, String webBaseUrl, Duration webTimeout) {}
}
