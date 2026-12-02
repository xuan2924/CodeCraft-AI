package ai.codecraft.common;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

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
    Copilot copilot,
    Exercise exercise
) {
    @ConstructorBinding
    public AppProperties {}

    public AppProperties(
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
        this(
            publicOrigin,
            problemsDir,
            encryptionKey,
            allowLocalModelUrls,
            bootstrapAdminUsername,
            bootstrapAdminPassword,
            sandbox,
            proxy,
            llm,
            copilot,
            new Exercise(Exercise.DEFAULT_MAX_UNFINISHED)
        );
    }

    public int maxUnfinishedExercises() {
        return exercise != null && exercise.maxUnfinished() > 0
            ? exercise.maxUnfinished()
            : Exercise.DEFAULT_MAX_UNFINISHED;
    }

    public record Sandbox(String nodes, String rpcKey) {}

    public record Proxy(Duration tokenTtl, String hmacSecret) {}

    public record Llm(Duration connectTimeout, Duration readTimeout, int maxConcurrent) {}

    public record Copilot(int maxSteps, int subagentMaxSteps, String webApiKey, String webBaseUrl, Duration webTimeout) {}

    public record Exercise(int maxUnfinished) {
        public static final int DEFAULT_MAX_UNFINISHED = 1;
    }
}
