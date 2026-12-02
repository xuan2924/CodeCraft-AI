package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.common.ApiResponse;
import ai.codecraft.health.HealthController;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.sandbox.SandboxRouter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;

class HealthControllerBoundaryTest {

    @Test
    void commonPackageHasNoReverseDependencyOnRedisOrSandbox() throws IOException {
        Path sourceRoot = findMainSourceRoot();
        Path common = sourceRoot.resolve("ai/codecraft/common");
        assertThat(common).isDirectory();

        List<String> offending;
        try (Stream<Path> files = Files.list(common)) {
            offending = files
                .filter(path -> path.getFileName().toString().endsWith(".java"))
                .filter(path -> declaresDependency(path, "ai.codecraft.redis") || declaresDependency(path, "ai.codecraft.sandbox"))
                .map(path -> path.getFileName().toString())
                .sorted()
                .toList();
        }

        assertThat(offending)
            .as("ai.codecraft.common must stay a leaf package; move dependent controllers out")
            .isEmpty();
        assertThat(common.resolve("HealthController.java")).doesNotExist();
        assertThat(sourceRoot.resolve("ai/codecraft/health/HealthController.java")).isRegularFile();
    }

    @Test
    void healthReportsUpWhenDatabaseRedisAndSandboxAreReachable() {
        JdbcClient jdbc = mock(JdbcClient.class);
        StatementSpec spec = mock(StatementSpec.class);
        @SuppressWarnings("unchecked")
        MappedQuerySpec<Integer> mapped = mock(MappedQuerySpec.class);
        when(jdbc.sql("SELECT 1")).thenReturn(spec);
        when(spec.query(Integer.class)).thenReturn(mapped);
        when(mapped.single()).thenReturn(1);

        RedisStateService redis = mock(RedisStateService.class);
        when(redis.ping()).thenReturn(true);
        SandboxRouter sandbox = mock(SandboxRouter.class);
        when(sandbox.healthAll()).thenReturn(Map.<String, Object>of("default", Map.of("ready", true)));

        ApiResponse<Map<String, Object>> response = new HealthController(jdbc, redis, sandbox).health();

        assertThat(response.data())
            .containsEntry("status", "UP")
            .containsEntry("db", "UP")
            .containsEntry("redis", "UP")
            .containsKey("sandboxNodes")
            .containsKey("timestamp");
    }

    @Test
    void healthReportsDegradedWhenDatabaseOrRedisFails() {
        JdbcClient jdbc = mock(JdbcClient.class);
        StatementSpec spec = mock(StatementSpec.class);
        @SuppressWarnings("unchecked")
        MappedQuerySpec<Integer> mapped = mock(MappedQuerySpec.class);
        when(jdbc.sql("SELECT 1")).thenReturn(spec);
        when(spec.query(Integer.class)).thenReturn(mapped);
        when(mapped.single()).thenThrow(new DataAccessResourceFailureException("database down"));

        RedisStateService redis = mock(RedisStateService.class);
        when(redis.ping()).thenReturn(false);
        SandboxRouter sandbox = mock(SandboxRouter.class);
        when(sandbox.healthAll()).thenReturn(Map.<String, Object>of());

        ApiResponse<Map<String, Object>> response = new HealthController(jdbc, redis, sandbox).health();

        assertThat(response.data())
            .containsEntry("status", "DEGRADED")
            .containsEntry("db", "DOWN")
            .containsEntry("redis", "DOWN");
    }

    private static boolean declaresDependency(Path sourceFile, String packageName) {
        try {
            String source = Files.readString(sourceFile);
            return source.contains("import " + packageName + ".");
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot read " + sourceFile, ex);
        }
    }

    private static Path findMainSourceRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            Path fromRepoRoot = current.resolve("backend/server/src/main/java");
            if (Files.isDirectory(fromRepoRoot.resolve("ai/codecraft"))) {
                return fromRepoRoot;
            }
            Path fromModuleRoot = current.resolve("src/main/java");
            if (Files.isDirectory(fromModuleRoot.resolve("ai/codecraft"))) {
                return fromModuleRoot;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate backend main source root from " + Path.of("").toAbsolutePath());
    }
}
