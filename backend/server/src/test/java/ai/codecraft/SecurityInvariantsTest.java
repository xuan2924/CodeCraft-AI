package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.codecraft.auth.PasswordHasher;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.OriginPolicy;
import ai.codecraft.common.TraceAndOriginFilter;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.model.SecretCipher;
import ai.codecraft.model.SsrfGuard;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SecurityInvariantsTest {

    private static AppProperties props(boolean allowLocal) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            allowLocal,
            "admin",
            "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "rpc-secret"),
            new AppProperties.Proxy(Duration.ofMinutes(5), "proxy-hmac-secret-test"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10))
        );
    }

    @Test
    void secretCipherRejectsCrossUserAadSwap() {
        SecretCipher cipher = new SecretCipher(props(false));
        UUID configId = UUID.randomUUID();
        String aadUserA = UUID.randomUUID() + ":" + configId;
        String aadUserB = UUID.randomUUID() + ":" + configId;

        SecretCipher.Sealed sealed = cipher.encrypt("sk-live-secret-123456", aadUserA);
        assertThat(cipher.decrypt(sealed.ciphertext(), sealed.iv(), aadUserA)).isEqualTo("sk-live-secret-123456");

        assertThatThrownBy(() -> cipher.decrypt(sealed.ciphertext(), sealed.iv(), aadUserB))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.INTERNAL_ERROR);

        assertThat(SecretCipher.mask("sk-live-secret-123456")).isEqualTo("sk-****3456");
    }

    @Test
    void ssrfGuardBlocksPrivateAndMetadataUnlessLocalEnabled() {
        SsrfGuard strict = new SsrfGuard(props(false));
        for (String blocked : new String[]{
            "http://api.openai.com/v1",
            "https://localhost:11434/v1",
            "https://127.0.0.1:8080/v1",
            "https://169.254.169.254/latest/meta-data",
            "https://10.0.0.5/v1",
            "https://100.64.0.1/v1"
        }) {
            assertThatThrownBy(() -> strict.validateBaseUrl(blocked))
                .as("Expected SSRF block for %s", blocked)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SSRF_BLOCKED);
        }

        SsrfGuard local = new SsrfGuard(props(true));
        assertThat(local.validateBaseUrl("http://127.0.0.1:11434/v1").getHost()).isEqualTo("127.0.0.1");
        assertThat(local.validateBaseUrl("http://localhost:11434/v1").getHost()).isEqualTo("localhost");
    }

    @Test
    void proxyTokenVerifiesAndExpiresWithControllableClock() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        ProxyTokenService svc = new ProxyTokenService(props(false), clock);
        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UUID modelId = UUID.randomUUID();

        String token = svc.issue(userId, exerciseId, modelId);
        ProxyTokenService.Claims claims = svc.verify(token);
        assertThat(claims.userId()).isEqualTo(userId);
        assertThat(claims.exerciseId()).isEqualTo(exerciseId);
        assertThat(claims.modelConfigId()).isEqualTo(modelId);

        // Tampered signature must fail
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("AA") ? "BB" : "AA");
        assertThatThrownBy(() -> svc.verify(tampered))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.UNAUTHORIZED);

        // Advance clock past TTL (5m)
        now.set(now.get().plus(Duration.ofMinutes(6)));
        assertThatThrownBy(() -> svc.verify(token))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.UNAUTHORIZED);
    }

    @Test
    void passwordHasherRoundTripsAndRejectsWrongPassword() {
        String hashed = PasswordHasher.hash("correct-horse-battery");
        assertThat(PasswordHasher.verify("correct-horse-battery", hashed)).isTrue();
        assertThat(PasswordHasher.verify("wrong-password", hashed)).isFalse();
    }

    @Test
    void traceAndOriginFilterBlocksCrossOriginMutationsAndPropagatesTraceId() throws Exception {
        TraceAndOriginFilter filter = new TraceAndOriginFilter(new OriginPolicy(props(false)));

        MockHttpServletRequest crossOrigin = new MockHttpServletRequest("POST", "/api/exercises");
        crossOrigin.addHeader("Origin", "https://evil.example");
        crossOrigin.addHeader("X-Request-Id", "trace-1234");
        MockHttpServletResponse crossRes = new MockHttpServletResponse();
        filter.doFilter(crossOrigin, crossRes, new MockFilterChain());
        assertThat(crossRes.getStatus()).isEqualTo(403);
        assertThat(crossRes.getHeader("X-Request-Id")).isEqualTo("trace-1234");

        MockHttpServletRequest sameOrigin = new MockHttpServletRequest("POST", "/api/exercises");
        sameOrigin.addHeader("Origin", "http://localhost:5173");
        sameOrigin.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(sameOrigin, okRes, chain);
        assertThat(okRes.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }
}
