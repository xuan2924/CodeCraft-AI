package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.model.LlmProxyController;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.StreamCallbacks;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.model.SecretCipher;
import ai.codecraft.model.SsrfGuard;
import ai.codecraft.redis.RedisStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HttpsURLConnection;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SsrfAndCipherTest {
    private static final String STRONG_HEX_KEY =
        "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";

    private static AppProperties props(String encryptionKey, boolean allowLocal) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            encryptionKey,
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
    void applicationYamlDefaultsAllowLocalModelUrlsToFalse() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application", new ClassPathResource("application.yml"));
        MockEnvironment env = new MockEnvironment();
        for (PropertySource<?> source : sources) {
            env.getPropertySources().addLast(source);
        }
        assertThat(env.getProperty("codecraft.allow-local-model-urls", Boolean.class)).isFalse();
    }

    @Test
    void secretCipherFailsClosedWhenKeyMissingOrWeakOutsideLocalDevProfile() {
        MockEnvironment defaultProfile = new MockEnvironment();
        MockEnvironment prodProfile = new MockEnvironment().withProperty("dummy", "1");
        prodProfile.setActiveProfiles("prod");
        MockEnvironment mixedProfile = new MockEnvironment();
        mixedProfile.setActiveProfiles("dev", "prod");

        for (MockEnvironment env : List.of(defaultProfile, prodProfile, mixedProfile)) {
            assertThatThrownBy(() -> new SecretCipher(props("", false), env))
                .as("Empty key must fail closed for profiles %s", List.of(env.getActiveProfiles()))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new SecretCipher(props("   ", false), env))
                .isInstanceOf(IllegalStateException.class);
        }

        for (String weak : List.of(
            "short-key",
            "0".repeat(64),
            "a".repeat(32),
            "abababababababababababababababab",
            "codecraft-local-dev-key",
            "changeme-please-replace-this-key-value-now"
        )) {
            assertThatThrownBy(() -> new SecretCipher(props(weak, false), prodProfile))
                .as("Weak key '%s' must fail closed in prod", weak)
                .isInstanceOf(IllegalStateException.class);
        }

        SecretCipher prodStrongHex = new SecretCipher(props(STRONG_HEX_KEY, false), prodProfile);
        SecretCipher.Sealed sealed = prodStrongHex.encrypt("sk-prod-123456", "u1:c1");
        assertThat(prodStrongHex.decrypt(sealed.ciphertext(), sealed.iv(), "u1:c1")).isEqualTo("sk-prod-123456");
        assertThat(prodStrongHex.toString()).doesNotContain(STRONG_HEX_KEY);

        String strongPassphrase = "K7gNU3sdo+OL0wNhqoVWhr3g6s1xYv72ol/pe/Unols=";
        SecretCipher prodStrongPass = new SecretCipher(props(strongPassphrase, false), prodProfile);
        SecretCipher.Sealed sealed2 = prodStrongPass.encrypt("sk-prod-abcdef", "u2:c2");
        assertThat(prodStrongPass.decrypt(sealed2.ciphertext(), sealed2.iv(), "u2:c2")).isEqualTo("sk-prod-abcdef");
    }

    @Test
    void secretCipherAllowsEmptyKeyFallbackOnlyInLocalDevProfiles() {
        for (String profile : List.of("dev", "local", "test")) {
            MockEnvironment devEnv = new MockEnvironment();
            devEnv.setActiveProfiles(profile);
            SecretCipher cipher = new SecretCipher(props("", false), devEnv);
            SecretCipher.Sealed sealed = cipher.encrypt("sk-dev-123456", "u1:c1");
            assertThat(cipher.decrypt(sealed.ciphertext(), sealed.iv(), "u1:c1")).isEqualTo("sk-dev-123456");
        }
    }

    @Test
    void ssrfGuardBlocksPrivateMetadataIpv6UlaAndMappedIpv6WithStrictDefaults() {
        SsrfGuard strict = new SsrfGuard(props(STRONG_HEX_KEY, false));
        List<String> blockedUrls = List.of(
            "https://0.0.0.0/v1",
            "https://0.1.2.3/v1",
            "https://127.0.0.1:8080/v1",
            "https://169.254.169.254/latest/meta-data",
            "https://100.100.100.200/latest/meta-data",
            "https://10.0.0.5/v1",
            "https://172.16.0.1/v1",
            "https://192.168.1.1/v1",
            "https://[::]/v1",
            "https://[::1]/v1",
            "https://[fc00::1]/v1",
            "https://[fd00:ec2::254]/latest/meta-data",
            "https://[fe80::1]/v1",
            "https://[::ffff:169.254.169.254]/latest/meta-data",
            "https://[::ffff:127.0.0.1]/v1",
            "https://[::ffff:10.0.0.1]/v1",
            "https://metadata.google.internal/computeMetadata/v1/",
            "http://api.openai.com/v1"
        );
        for (String url : blockedUrls) {
            assertThatThrownBy(() -> strict.validateBaseUrl(url))
                .as("Strict SsrfGuard must block %s", url)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SSRF_BLOCKED);
        }
    }

    @Test
    void ssrfGuardBlocksPublicDomainResolvingToPrivateOrMetadataOrMappedIpv6() throws Exception {
        AtomicReference<InetAddress[]> resolved = new AtomicReference<>();
        SsrfGuard.DnsResolver fakeDns = host -> {
            if ("api.openai.com".equals(host)) {
                return new InetAddress[]{InetAddress.getByAddress("api.openai.com", new byte[]{93, (byte) 184, (byte) 216, 34})};
            }
            if ("api.attacker.example".equals(host)) {
                return resolved.get();
            }
            throw new UnknownHostException(host);
        };
        SsrfGuard strict = new SsrfGuard(props(STRONG_HEX_KEY, false), fakeDns);

        InetAddress publicIp = InetAddress.getByAddress("api.attacker.example", new byte[]{93, (byte) 184, (byte) 216, 34});
        InetAddress rawMappedMetadata = Inet6Address.getByAddress(
            "api.attacker.example",
            new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 169, (byte) 254, (byte) 169, (byte) 254},
            -1
        );
        InetAddress rawMappedPrivate = Inet6Address.getByAddress(
            "api.attacker.example",
            new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 10, 0, 0, 1},
            -1
        );
        InetAddress rawNat64Metadata = Inet6Address.getByAddress(
            "api.attacker.example",
            new byte[]{0, 0x64, (byte) 0xff, (byte) 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 169, (byte) 254, (byte) 169, (byte) 254},
            -1
        );

        List<InetAddress[]> forbiddenSets = List.of(
            new InetAddress[]{InetAddress.getByAddress(new byte[]{10, 0, 0, 5})},
            new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})},
            new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})},
            new InetAddress[]{InetAddress.getByAddress(new byte[]{0, 0, 0, 0})},
            new InetAddress[]{InetAddress.getByName("::1")},
            new InetAddress[]{InetAddress.getByName("fd00:ec2::254")},
            new InetAddress[]{InetAddress.getByName("fc12::1")},
            new InetAddress[]{InetAddress.getByName("fe80::1")},
            new InetAddress[]{rawMappedMetadata},
            new InetAddress[]{rawMappedPrivate},
            new InetAddress[]{rawNat64Metadata},
            new InetAddress[]{publicIp, InetAddress.getByAddress(new byte[]{10, 0, 0, 5})}
        );

        for (InetAddress[] addrs : forbiddenSets) {
            resolved.set(addrs);
            assertThatThrownBy(() -> strict.validateBaseUrl("https://api.attacker.example/v1"))
                .as("Domain resolving to %s must be blocked", List.of(addrs))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SSRF_BLOCKED);
        }

        SsrfGuard.ValidatedEndpoint ok = strict.validateAndResolve("https://api.openai.com/v1");
        assertThat(ok.uri().getHost()).isEqualTo("api.openai.com");
        assertThat(ok.pinnedAddress().getHostAddress()).isEqualTo("93.184.216.34");
    }

    @Test
    void ssrfGuardAllowLocalPermitsExplicitLoopbackAndOllamaButStillBlocksMetadataAndPrivate() throws Exception {
        Map<String, InetAddress[]> dnsTable = Map.of(
            "localhost", new InetAddress[]{InetAddress.getByAddress("localhost", new byte[]{127, 0, 0, 1})},
            "ollama", new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{(byte) 172, 18, 0, 5})},
            "host.docker.internal", new InetAddress[]{InetAddress.getByAddress("host.docker.internal", new byte[]{(byte) 192, (byte) 168, 65, (byte) 254})},
            "api.openai.com", new InetAddress[]{InetAddress.getByAddress("api.openai.com", new byte[]{93, (byte) 184, (byte) 216, 34})},
            "rebind.example", new InetAddress[]{InetAddress.getByAddress("rebind.example", new byte[]{127, 0, 0, 1})}
        );
        SsrfGuard.DnsResolver fakeDns = host -> {
            if (dnsTable.containsKey(host)) {
                return dnsTable.get(host);
            }
            return InetAddress.getAllByName(host);
        };
        SsrfGuard local = new SsrfGuard(props(STRONG_HEX_KEY, true), fakeDns);

        assertThat(local.validateBaseUrl("http://localhost:11434/v1").getHost()).isEqualTo("localhost");
        assertThat(local.validateBaseUrl("http://127.0.0.1:11434/v1").getHost()).isEqualTo("127.0.0.1");
        assertThat(local.validateBaseUrl("http://[::1]:11434/v1").getHost()).isEqualTo("[::1]");
        assertThat(local.validateBaseUrl("http://ollama:11434/v1").getHost()).isEqualTo("ollama");
        assertThat(local.validateBaseUrl("http://host.docker.internal:11434/v1").getHost()).isEqualTo("host.docker.internal");
        assertThat(local.validateBaseUrl("https://api.openai.com/v1").getHost()).isEqualTo("api.openai.com");

        List<String> stillBlocked = List.of(
            "http://169.254.169.254/latest/meta-data",
            "https://169.254.169.254/latest/meta-data",
            "http://[fd00:ec2::254]/latest/meta-data",
            "https://[fd00:ec2::254]/latest/meta-data",
            "http://[fe80::1]/v1",
            "http://[fc00::1]/v1",
            "http://0.0.0.0:11434/v1",
            "http://[::]:11434/v1",
            "http://100.100.100.200/latest/meta-data",
            "http://metadata.google.internal/computeMetadata/v1/",
            "http://[::ffff:169.254.169.254]/latest/meta-data",
            "http://10.0.0.5:11434/v1",
            "https://rebind.example/v1",
            "http://api.openai.com/v1"
        );
        for (String url : stillBlocked) {
            assertThatThrownBy(() -> local.validateBaseUrl(url))
                .as("Even with allowLocal=true, SsrfGuard must block %s", url)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SSRF_BLOCKED);
        }

        // Even explicit 'ollama' hostname must be blocked if DNS resolves to metadata/link-local
        SsrfGuard poisonedOllama = new SsrfGuard(
            props(STRONG_HEX_KEY, true),
            host -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})}
        );
        assertThatThrownBy(() -> poisonedOllama.validateBaseUrl("http://ollama:11434/v1"))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.SSRF_BLOCKED);
    }

    @Test
    void dnsRebindingToctouPreventedByPinnedHttpConnection() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/ping", exchange -> {
            byte[] payload = "pinned-ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AtomicInteger dnsCalls = new AtomicInteger();
            SsrfGuard.DnsResolver rebindingDns = host -> {
                if (!"ollama".equals(host)) {
                    throw new UnknownHostException(host);
                }
                if (dnsCalls.incrementAndGet() == 1) {
                    return new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{127, 0, 0, 1})};
                }
                return new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})};
            };
            SsrfGuard guard = new SsrfGuard(props(STRONG_HEX_KEY, true), rebindingDns);

            SsrfGuard.ValidatedEndpoint endpoint = guard.validateAndResolve("http://ollama:" + port + "/v1");
            assertThat(dnsCalls.get()).isEqualTo(1);

            HttpURLConnection conn = guard.openPinnedConnection(
                endpoint,
                URI.create("http://ollama:" + port + "/v1/ping"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(2)
            );
            try {
                assertThat(conn.getInstanceFollowRedirects()).isFalse();
                assertThat(conn.getResponseCode()).isEqualTo(200);
                try (InputStream in = conn.getInputStream()) {
                    assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("pinned-ok");
                }
            } finally {
                conn.disconnect();
            }
            // No second DNS lookup happened during connection
            assertThat(dnsCalls.get()).isEqualTo(1);

            // Subsequent validation observes the rebound metadata IP and rejects it
            assertThatThrownBy(() -> guard.validateAndResolve("http://ollama:" + port + "/v1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SSRF_BLOCKED);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void httpsPinnedConnectionConnectsStrictlyToPinnedIpIgnoringOsDnsAndBlocksHostMismatch() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
            int port = listener.getLocalPort();
            CountDownLatch accepted = new CountDownLatch(1);
            Thread acceptThread = Thread.ofVirtual().start(() -> {
                try (Socket client = listener.accept()) {
                    assertThat(client).isNotNull();
                    accepted.countDown();
                } catch (Exception ignored) {
                    // closed on cleanup
                }
            });

            SsrfGuard guard = new SsrfGuard(props(STRONG_HEX_KEY, false));
            URI fakeDomainUri = URI.create("https://rebind.nonexistent.invalid:" + port + "/v1");
            SsrfGuard.ValidatedEndpoint pinned = new SsrfGuard.ValidatedEndpoint(
                fakeDomainUri,
                List.of(InetAddress.getByAddress("rebind.nonexistent.invalid", new byte[]{127, 0, 0, 1}))
            );

            assertThatThrownBy(() -> guard.openPinnedConnection(
                pinned,
                URI.create("https://evil-redirect.example:" + port + "/v1"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(2)
            ))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SSRF_BLOCKED);

            HttpURLConnection conn = guard.openPinnedConnection(
                pinned,
                URI.create("https://rebind.nonexistent.invalid:" + port + "/v1/chat"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(2)
            );
            try {
                assertThat(conn).isInstanceOf(HttpsURLConnection.class);
                assertThat(conn.getInstanceFollowRedirects()).isFalse();
                try {
                    conn.connect();
                } catch (Exception ignored) {
                    // Expected TLS handshake failure because raw test listener closes immediately after TCP accept
                }
                assertThat(accepted.await(2, TimeUnit.SECONDS))
                    .as("Pinned HTTPS socket must connect TCP directly to pinned IP ignoring OS DNS")
                    .isTrue();
            } finally {
                conn.disconnect();
                acceptThread.join(2000);
            }
        }
    }

    @Test
    void llmProxyControllerPinsResolvedIpAndPreventsDnsRebinding() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] payload = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            int port = server.getAddress().getPort();
            AtomicInteger dnsCalls = new AtomicInteger();
            SsrfGuard.DnsResolver rebindingDns = host -> {
                if (!"ollama".equals(host)) {
                    throw new UnknownHostException(host);
                }
                if (dnsCalls.incrementAndGet() == 1) {
                    return new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{127, 0, 0, 1})};
                }
                return new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})};
            };
            AppProperties p = props(STRONG_HEX_KEY, true);
            SsrfGuard guard = new SsrfGuard(p, rebindingDns);

            ProxyTokenService tokenService = mock(ProxyTokenService.class);
            ModelConfigService configService = mock(ModelConfigService.class);
            ExerciseService exerciseService = mock(ExerciseService.class);
            RedisStateService redis = mock(RedisStateService.class);
            UUID userId = UUID.randomUUID();
            UUID exerciseId = UUID.randomUUID();
            UUID modelId = UUID.randomUUID();
            when(tokenService.verify("proxy-tok"))
                .thenReturn(new ProxyTokenService.Claims(userId, exerciseId, modelId, 0L));
            when(exerciseService.findStateForOwner(userId, exerciseId)).thenReturn(Optional.of("ACTIVE"));
            when(configService.resolvePersonal(userId, modelId)).thenReturn(new ModelTarget(
                modelId, userId, "PERSONAL", "local-ollama", "CUSTOM", ModelProtocol.OPENAI_CHAT,
                "http://ollama:" + port + "/v1", "qwen2.5", "sk-real-secret",
                32768, 4096, false, null, null, 0.2
            ));

            LlmProxyController controller = new LlmProxyController(
                tokenService, configService, exerciseService, redis, guard, new ObjectMapper(), exec, p);

            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/internal/llm-proxy/v1/chat/completions");
            req.addHeader("Authorization", "Bearer proxy-tok");
            req.addHeader(ProxyTokenService.BRIDGE_EXERCISE_HEADER, exerciseId.toString());
            req.addHeader(
                ProxyTokenService.BRIDGE_SIGNATURE_HEADER,
                ProxyTokenService.signBridgeExercise(exerciseId.toString(), p.sandbox().rpcKey())
            );
            req.setContentType("application/json");
            req.setContent("{\"model\":\"qwen2.5\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse res = new MockHttpServletResponse();

            controller.forward(req, res);

            assertThat(dnsCalls.get()).isEqualTo(1);
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getContentAsString()).contains("\"content\":\"ok\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void modelGatewayPinsResolvedIpAndPreventsDnsRebinding() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String sse = ""
                + "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"model\":\"qwen2.5\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"OK\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"model\":\"qwen2.5\","
                + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}\n\n"
                + "data: [DONE]\n\n";
            byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            int port = server.getAddress().getPort();
            AtomicInteger dnsCalls = new AtomicInteger();
            SsrfGuard.DnsResolver rebindingDns = host -> {
                if (!"ollama".equals(host)) {
                    throw new UnknownHostException(host);
                }
                if (dnsCalls.incrementAndGet() == 1) {
                    return new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{127, 0, 0, 1})};
                }
                return new InetAddress[]{InetAddress.getByAddress("ollama", new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})};
            };
            AppProperties p = props(STRONG_HEX_KEY, true);
            SsrfGuard guard = new SsrfGuard(p, rebindingDns);
            ModelConfigService configService = mock(ModelConfigService.class);
            ModelGateway gateway = new ModelGateway(guard, configService, p, exec);

            ModelTarget target = new ModelTarget(
                UUID.randomUUID(), UUID.randomUUID(), "PERSONAL", "local-ollama", "CUSTOM", ModelProtocol.OPENAI_CHAT,
                "http://ollama:" + port + "/v1", "qwen2.5", "sk-real-secret",
                32768, 4096, false, null, null, 0.2
            );
            StringBuilder streamed = new StringBuilder();
            StreamCallbacks callbacks = new StreamCallbacks(streamed::append, ignored -> { }, ignored -> { });

            ChatResult result = gateway.streamChat(
                target.ownerUserId(), UUID.randomUUID(), "TEST", target,
                List.of(UserMessage.from("hi")), List.of(), 64, callbacks
            );

            assertThat(dnsCalls.get()).isEqualTo(1);
            assertThat(result.aiMessage().text()).isEqualTo("OK");
            assertThat(streamed.toString()).isEqualTo("OK");
        } finally {
            server.stop(0);
        }
    }
}
