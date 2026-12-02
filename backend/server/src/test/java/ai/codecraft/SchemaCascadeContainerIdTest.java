package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Deterministic coverage for the docker CLI output parsing used by
 * {@link SchemaCascadeIntegrationTest}; no Docker daemon is required.
 */
class SchemaCascadeContainerIdTest {
    private static final String CONTAINER_ID =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void extractsContainerIdFromCleanStdout() {
        assertThat(SchemaCascadeIntegrationTest.extractContainerId(CONTAINER_ID + "\n"))
            .isEqualTo(CONTAINER_ID);
    }

    @Test
    void extractsContainerIdWhenColdCachePullProgressIsInterleaved() {
        // Shape of the CI failure: docker run merges stderr pull progress before the ID line.
        String output = """
            Unable to find image 'postgres:17' locally
            17: Pulling from library/postgres
            a2abf6c4d29d: Pull complete
            Digest: sha256:deadbeef
            Status: Downloaded newer image for postgres:17
            %s
            """.formatted(CONTAINER_ID);

        assertThat(SchemaCascadeIntegrationTest.extractContainerId(output)).isEqualTo(CONTAINER_ID);
    }

    @Test
    void rejectsOutputWithoutFullContainerId() {
        assertThatThrownBy(() -> SchemaCascadeIntegrationTest.extractContainerId(
            "Error response from daemon: page not found\n"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("64-character container id");
    }
}
