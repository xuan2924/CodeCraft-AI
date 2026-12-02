package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.codecraft.auth.AuthModels.ChangePasswordRequest;
import ai.codecraft.auth.AuthModels.CreateUserRequest;
import ai.codecraft.auth.AuthModels.LoginRequest;
import ai.codecraft.auth.AuthModels.ResetPasswordRequest;
import ai.codecraft.auth.AuthModels.UserView;
import ai.codecraft.auth.AuthService.LoginResult;
import ai.codecraft.common.AppProperties;
import ai.codecraft.redis.RedisStateService.ControlLease;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SecretRedactionTest {

    private static AppProperties secretBearingProperties() {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "encryption-key-PLAINTEXT",
            false,
            "admin",
            "bootstrap-password-PLAINTEXT",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "sandbox-rpc-key-PLAINTEXT"),
            new AppProperties.Proxy(Duration.ofMinutes(5), "proxy-hmac-secret-PLAINTEXT"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "copilot-api-key-PLAINTEXT", "https://api.tavily.com/", Duration.ofSeconds(10)),
            new AppProperties.Exercise(2));
    }

    @Test
    void appPropertiesToStringNeverExposesSecretsIncludingNestedRecords() {
        AppProperties props = secretBearingProperties();

        assertThat(props.toString())
            .doesNotContain("encryption-key-PLAINTEXT")
            .doesNotContain("bootstrap-password-PLAINTEXT")
            .doesNotContain("sandbox-rpc-key-PLAINTEXT")
            .doesNotContain("proxy-hmac-secret-PLAINTEXT")
            .doesNotContain("copilot-api-key-PLAINTEXT")
            .contains("****")
            .contains("http://localhost:5173");

        assertThat(props.sandbox().toString()).doesNotContain("sandbox-rpc-key-PLAINTEXT");
        assertThat(props.proxy().toString()).doesNotContain("proxy-hmac-secret-PLAINTEXT");
        assertThat(props.copilot().toString()).doesNotContain("copilot-api-key-PLAINTEXT");
    }

    @Test
    void passwordRequestRecordsRedactPlaintextPasswords() {
        assertThat(new LoginRequest("alice", "login-password-PLAINTEXT").toString())
            .doesNotContain("login-password-PLAINTEXT")
            .contains("alice");

        assertThat(new CreateUserRequest("bob", "create-password-PLAINTEXT", "USER").toString())
            .doesNotContain("create-password-PLAINTEXT")
            .contains("bob");

        assertThat(new ChangePasswordRequest("current-password-PLAINTEXT", "new-password-PLAINTEXT").toString())
            .doesNotContain("current-password-PLAINTEXT")
            .doesNotContain("new-password-PLAINTEXT");

        assertThat(new ResetPasswordRequest("reset-password-PLAINTEXT").toString())
            .doesNotContain("reset-password-PLAINTEXT");
    }

    @Test
    void loginResultRedactsRawSessionToken() {
        UserView user = new UserView(UUID.randomUUID(), "alice", "USER", false, Instant.parse("2026-12-01T00:00:00Z"));
        LoginResult result = new LoginResult("raw-session-token-PLAINTEXT", user);

        assertThat(result.toString())
            .doesNotContain("raw-session-token-PLAINTEXT")
            .contains("alice");
    }

    @Test
    void controlLeaseRedactsControlToken() {
        ControlLease lease = new ControlLease("ACQUIRED", "control-token-PLAINTEXT", 7L);

        assertThat(lease.toString())
            .doesNotContain("control-token-PLAINTEXT")
            .contains("ACQUIRED")
            .contains("7");
    }

    @Test
    void redactionHandlesNullAndEmptySecretsWithoutThrowing() {
        AppProperties props = new AppProperties(
            "http://localhost:5173",
            "problems",
            null,
            false,
            "admin",
            "",
            null,
            null,
            null,
            null,
            null);

        assertThat(props.toString()).contains("AppProperties[").contains("http://localhost:5173");
        assertThat(new LoginRequest("alice", null).toString()).contains("alice");
        assertThat(new ControlLease("HELD", "", 0L).toString()).contains("HELD");
    }
}
