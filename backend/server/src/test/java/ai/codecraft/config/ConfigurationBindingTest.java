package ai.codecraft.config;

import static org.assertj.core.api.Assertions.assertThat;

import ai.codecraft.modules.identity.config.IdentitySettings;
import ai.codecraft.modules.modelaccess.config.ModelCredentialRotationProperties;
import ai.codecraft.modules.modelaccess.config.ModelSecurityProperties;
import ai.codecraft.modules.status.config.StatusProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;

@ExtendWith(OutputCaptureExtension.class)
class ConfigurationBindingTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({IdentitySettings.class, StatusProperties.class, ModelCredentialRotationProperties.class, ModelSecurityProperties.class})
    static class Bindings { }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withInitializer(context -> {
            // Test missing values and defaults against the fixture, not the developer's configuration.
            var sources = context.getEnvironment().getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        })
        .withUserConfiguration(Bindings.class)
        .withPropertyValues("identity.public-origin=https://example.test", "tracer.sandbox-port=9090");

    @Test
    void bindsImmutableSettingsAndDefaultsWithoutComponentOrValueInjection() {
        runner.withPropertyValues("identity.fingerprint-key=" + "01".repeat(32)).run(context -> {
            assertThat(context).hasNotFailed();
            IdentitySettings settings = context.getBean(IdentitySettings.class);
            assertThat(settings.secureCookie()).isTrue();
            assertThat(settings.bootstrapUsername()).isEmpty();
            assertThat(settings.bootstrapPassword()).isEmpty();
            byte[] copy = settings.fingerprintKey();
            copy[0] = 0;
            assertThat(settings.fingerprintKey()[0]).isEqualTo((byte) 1);
            assertThat(context.getBean(StatusProperties.class).sandboxPort()).isEqualTo(9090);
            assertThat(context.getBean(ModelCredentialRotationProperties.class).enabled()).isFalse();
        });
    }

    @Test
    void credentialRotationRequiresExplicitConfigurationOptIn() {
        runner.withPropertyValues("identity.fingerprint-key=" + "01".repeat(32), "model.credential-rotation.enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ModelCredentialRotationProperties.class).enabled()).isTrue();
        });
    }

    @Test
    void malformedSecretFailsWithoutLoggingItsValue(CapturedOutput output) {
        String invalidFixture = "invalid-secret-must-not-appear-in-logs";
        runner.withPropertyValues("identity.fingerprint-key=" + invalidFixture).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
        assertThat(output.getAll()).doesNotContain(invalidFixture);
    }

    @Test
    void malformedWrappingKeyConfigurationDoesNotLogItsValue(CapturedOutput output) {
        String invalidFixture = "fixture-wrapping-secret-must-not-appear";
        runner.withPropertyValues("identity.fingerprint-key=" + "01".repeat(32), "model.security.active-key-id=fixture", "model.security.keys=fixture:" + invalidFixture)
            .run(context -> assertThat(context).hasFailed());
        assertThat(output.getAll()).doesNotContain(invalidFixture);
    }

    @Test
    void missingFingerprintKeyFailsClosed() {
        runner.run(context -> assertThat(context.getStartupFailure())
            .hasRootCauseInstanceOf(IllegalArgumentException.class)
            .hasRootCauseMessage("Set IDENTITY_FINGERPRINT_KEY to 32 random bytes encoded as hex"));
    }

    @Test
    void invalidSandboxPortFailsClosed() {
        runner.withPropertyValues("identity.fingerprint-key=" + "01".repeat(32), "tracer.sandbox-port=0")
            .run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("SANDBOX_PORT must be between 1 and 65535"));
    }
}
