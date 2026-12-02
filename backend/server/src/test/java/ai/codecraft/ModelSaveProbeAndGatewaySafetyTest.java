package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.ApiResponse;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelController;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelConfigRequest;
import ai.codecraft.model.ModelDtos.ModelConfigView;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelSaveResult;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.StreamCallbacks;
import ai.codecraft.model.ModelDtos.TestConnectionResult;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.model.ModelSaveProbeService;
import ai.codecraft.model.SecretCipher;
import ai.codecraft.model.SsrfGuard;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

class ModelSaveProbeAndGatewaySafetyTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static AppProperties props(Duration connectTimeout, Duration readTimeout, int maxConcurrent) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            true,
            "admin",
            "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "rpc-secret"),
            new AppProperties.Proxy(Duration.ofMinutes(5), "proxy-hmac-secret-test"),
            new AppProperties.Llm(connectTimeout, readTimeout, maxConcurrent),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10))
        );
    }

    @Test
    void secretCipherMaskNeverEchoesFullPlaintextForShortKeys() {
        assertThat(SecretCipher.mask(null)).isEqualTo("****");
        assertThat(SecretCipher.mask("")).isEqualTo("****");
        assertThat(SecretCipher.mask("a")).isEqualTo("****");
        assertThat(SecretCipher.mask("123456")).isEqualTo("****");

        String sevenCharKey = "abc1234";
        String maskedSeven = SecretCipher.mask(sevenCharKey);
        assertThat(maskedSeven).doesNotContain("abc").doesNotContain("1234");
        assertThat(maskedSeven).isEqualTo("****");

        String eightCharKey = "abcd1234";
        String maskedEight = SecretCipher.mask(eightCharKey);
        assertThat(maskedEight).doesNotContain("abcd").doesNotContain("1234");
        assertThat(maskedEight).isEqualTo("****");

        assertThat(SecretCipher.mask("sk-live-secret-123456")).isEqualTo("sk-****3456");
    }

    @Test
    void modelConfigRequestToStringMasksApiKey() {
        ModelConfigRequest req = new ModelConfigRequest(
            "My Model",
            "OPENAI",
            ModelProtocol.OPENAI_CHAT,
            "https://api.openai.com/v1",
            "gpt-4o",
            "sk-very-secret-key-9876",
            128000,
            4096,
            "OFF",
            null,
            null,
            0.2,
            null
        );
        String str = req.toString();
        assertThat(str)
            .doesNotContain("sk-very-secret-key-9876")
            .doesNotContain("very-secret-key")
            .contains("sk-****9876");

        ModelConfigRequest shortKeyReq = new ModelConfigRequest(
            "Short",
            "OPENAI",
            ModelProtocol.OPENAI_CHAT,
            "https://api.openai.com/v1",
            "gpt-4o",
            "abc1234",
            128000,
            4096,
            "OFF",
            null,
            null,
            null,
            null
        );
        assertThat(shortKeyReq.toString())
            .doesNotContain("abc1234")
            .contains("****");
    }

    @Test
    void personalModelSaveSynchronouslyProbesAndReturnsExplicitResult() {
        ModelConfigService configService = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        ModelController controller = new ModelController(
            configService, gateway, new ModelSaveProbeService(configService, gateway));

        UserSession user = new UserSession(UUID.randomUUID(), "alice", "USER", "hash-user");
        MockHttpServletRequest httpReq = new MockHttpServletRequest("POST", "/api/models");
        httpReq.setAttribute(AuthInterceptor.SESSION_ATTR, user);

        ModelConfigRequest body = modelRequest("My Model");
        UUID configId = UUID.randomUUID();
        ModelConfigView saved = modelView(configId);
        ModelTarget target = modelTarget(configId);
        TestConnectionResult probe = new TestConnectionResult(false, 12L, "gpt-4o-mini", null, "connection refused");

        when(configService.createPersonal(eq(user), any(ModelConfigRequest.class))).thenReturn(saved);
        when(configService.updatePersonal(eq(user), eq(configId), any(ModelConfigRequest.class))).thenReturn(saved);
        when(configService.resolvePersonal(user.userId(), configId)).thenReturn(target);
        when(gateway.testConnection(user.userId(), target)).thenReturn(probe);

        ApiResponse<ModelSaveResult> created = controller.createPersonal(body, httpReq);
        assertThat(created.data().config()).isEqualTo(saved);
        assertThat(created.data().probe()).isEqualTo(probe);

        ApiResponse<ModelSaveResult> updated = controller.updatePersonal(configId, body, httpReq);
        assertThat(updated.data().config()).isEqualTo(saved);
        assertThat(updated.data().probe()).isEqualTo(probe);

        verify(gateway, times(2)).testConnection(user.userId(), target);
    }

    @Test
    void platformModelSaveSynchronouslyProbesRoleTargetAndReturnsExplicitResult() {
        ModelConfigService configService = mock(ModelConfigService.class);
        ModelGateway gateway = mock(ModelGateway.class);
        ModelController controller = new ModelController(
            configService, gateway, new ModelSaveProbeService(configService, gateway));

        UserSession admin = new UserSession(UUID.randomUUID(), "root", "ADMIN", "hash-admin");
        MockHttpServletRequest httpReq = new MockHttpServletRequest("PUT", "/api/admin/models/INTERVIEWER");
        httpReq.setAttribute(AuthInterceptor.SESSION_ATTR, admin);

        ModelConfigRequest body = modelRequest("Platform");
        UUID configId = UUID.randomUUID();
        ModelConfigView saved = new ModelConfigView(
            configId,
            "PLATFORM",
            "INTERVIEWER",
            "Platform",
            "CUSTOM",
            ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:9/v1",
            "gpt-4o-mini",
            "sk-****1234",
            128000,
            4096,
            "OFF",
            null,
            null,
            null,
            Instant.now()
        );
        ModelTarget target = modelTarget(configId);
        TestConnectionResult probe = new TestConnectionResult(true, 34L, "gpt-4o-mini", "OK", null);

        when(configService.upsertPlatform(eq(admin), eq("INTERVIEWER"), any(ModelConfigRequest.class))).thenReturn(saved);
        when(configService.resolvePlatformRole("INTERVIEWER")).thenReturn(target);
        when(gateway.testConnection(admin.userId(), target)).thenReturn(probe);

        ApiResponse<ModelSaveResult> response = controller.upsertPlatform("INTERVIEWER", body, httpReq);

        assertThat(response.data().config()).isEqualTo(saved);
        assertThat(response.data().probe()).isEqualTo(probe);
        verify(gateway).testConnection(admin.userId(), target);
    }

    @Test
    void probeSucceedsForAnthropicThinkingEnabledModel() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            requestCount.incrementAndGet();
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            String sse = ""
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                + "\"role\":\"assistant\",\"model\":\"claude-sonnet-4-20250514\",\"content\":[],"
                + "\"stop_reason\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"pondering\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":1,"
                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"OK\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":1}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":5}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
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
            AppProperties p = props(Duration.ofSeconds(2), Duration.ofSeconds(5), 2);
            SsrfGuard guard = new SsrfGuard(p);
            ModelConfigService configService = mock(ModelConfigService.class);
            ModelGateway gateway = new ModelGateway(guard, configService, p, exec);

            ModelTarget target = new ModelTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PERSONAL",
                "claude-thinking",
                "ANTHROPIC",
                ModelProtocol.ANTHROPIC,
                "http://127.0.0.1:" + port + "/v1",
                "claude-sonnet-4-20250514",
                "sk-ant-secret-key-1234",
                200000,
                8192,
                true,
                null,
                1024,
                null
            );

            TestConnectionResult res = gateway.testConnection(target.ownerUserId(), target);

            assertThat(res.ok()).as("Probe error: %s", res.error()).isTrue();
            assertThat(res.preview()).isEqualTo("OK");
            assertThat(requestCount.get()).isEqualTo(1);
            JsonNode json = MAPPER.readTree(capturedBody.get());
            assertThat(json.path("max_tokens").asInt()).isGreaterThan(1024);
            assertThat(json.path("thinking").path("type").asText()).isEqualTo("enabled");
            assertThat(json.path("thinking").path("budget_tokens").asInt()).isEqualTo(1024);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeUsesShortTimeoutAndNeverAutoRetriesOnTimeout() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requestCount.incrementAndGet();
            try {
                releaseServer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            int port = server.getAddress().getPort();
            // Even when global readTimeout is 120s, capture the effective probe readTimeout passed to SsrfGuard
            AtomicReference<Duration> observedProbeReadTimeout = new AtomicReference<>();
            AppProperties longProps = props(Duration.ofSeconds(15), Duration.ofSeconds(120), 2);
            SsrfGuard observingGuard = new SsrfGuard(longProps) {
                @Override
                public HttpURLConnection openPinnedConnection(
                    ValidatedEndpoint endpoint,
                    URI targetUri,
                    Duration connectTimeout,
                    Duration readTimeout
                ) throws IOException {
                    observedProbeReadTimeout.set(readTimeout);
                    // Fail fast in this test socket while still verifying the short probe timeout cap
                    return super.openPinnedConnection(endpoint, targetUri, connectTimeout, Duration.ofMillis(200));
                }
            };
            ModelConfigService configService = mock(ModelConfigService.class);
            ModelGateway gateway = new ModelGateway(observingGuard, configService, longProps, exec);

            ModelTarget target = new ModelTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PERSONAL",
                "slow-openai",
                "OPENAI",
                ModelProtocol.OPENAI_CHAT,
                "http://127.0.0.1:" + port + "/v1",
                "gpt-4o-mini",
                "sk-slow-secret-1234",
                128000,
                4096,
                false,
                null,
                null,
                0.2
            );

            TestConnectionResult res = gateway.testConnection(target.ownerUserId(), target);

            assertThat(res.ok()).isFalse();
            assertThat(res.error()).isNotBlank();
            assertThat(requestCount.get()).isEqualTo(1);
            assertThat(observedProbeReadTimeout.get()).isNotNull();
            assertThat(observedProbeReadTimeout.get()).isLessThanOrEqualTo(Duration.ofSeconds(15));
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }

    @Test
    void streamChatActivelyCancelsUpstreamOnTimeoutAndReleasesConcurrencyGate() throws Exception {
        AtomicInteger acceptedCount = new AtomicInteger();
        CountDownLatch firstUpstreamClosed = new CountDownLatch(1);
        CountDownLatch keepServerAlive = new CountDownLatch(1);
        // serverSocket must close before the pools are awaited; otherwise the accept loop blocks forever
        try (ExecutorService serverPool = Executors.newCachedThreadPool();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
             ServerSocket serverSocket = new ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))) {
            serverPool.submit(() -> {
                while (!serverSocket.isClosed()) {
                    try {
                        Socket sock = serverSocket.accept();
                        int reqIndex = acceptedCount.incrementAndGet();
                        serverPool.submit(() -> handleRawSseSocket(sock, reqIndex, firstUpstreamClosed, keepServerAlive));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });

            int port = serverSocket.getLocalPort();
            // maxConcurrent = 1 so any leaked permit immediately blocks/fails the second call
            AppProperties p = props(Duration.ofSeconds(2), Duration.ofMillis(250), 1);
            SsrfGuard guard = new SsrfGuard(p);
            ModelConfigService configService = mock(ModelConfigService.class);
            ModelGateway gateway = new ModelGateway(guard, configService, p, exec);

            ModelTarget target = new ModelTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PERSONAL",
                "cancel-test",
                "OPENAI",
                ModelProtocol.OPENAI_CHAT,
                "http://127.0.0.1:" + port + "/v1",
                "gpt-4o-mini",
                "sk-cancel-secret-1234",
                128000,
                4096,
                false,
                null,
                null,
                0.2
            );

            assertThatThrownBy(() -> gateway.streamChat(
                target.ownerUserId(), UUID.randomUUID(), "COPILOT", target,
                List.of(UserMessage.from("hello")), List.of(), 64, StreamCallbacks.noop()
            ))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNAVAILABLE);

            assertThat(firstUpstreamClosed.await(2, TimeUnit.SECONDS))
                .as("Upstream TCP connection must be actively disconnected on timeout")
                .isTrue();
            assertThat(acceptedCount.get()).isEqualTo(1);

            ChatResult second = gateway.streamChat(
                target.ownerUserId(), UUID.randomUUID(), "COPILOT", target,
                List.of(UserMessage.from("second")), List.of(), 64, StreamCallbacks.noop()
            );
            assertThat(second.aiMessage().text()).isEqualTo("OK");
            assertThat(acceptedCount.get()).isEqualTo(2);
            keepServerAlive.countDown();
        }
    }

    @Test
    void streamChatActivelyCancelsUpstreamOnInterruptAndReleasesConcurrencyGate() throws Exception {
        AtomicInteger acceptedCount = new AtomicInteger();
        CountDownLatch firstRequestArrived = new CountDownLatch(1);
        CountDownLatch firstUpstreamClosed = new CountDownLatch(1);
        CountDownLatch keepServerAlive = new CountDownLatch(1);
        // serverSocket must close before the pools are awaited; otherwise the accept loop blocks forever
        try (ExecutorService serverPool = Executors.newCachedThreadPool();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
             ServerSocket serverSocket = new ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))) {
            serverPool.submit(() -> {
                while (!serverSocket.isClosed()) {
                    try {
                        Socket sock = serverSocket.accept();
                        int reqIndex = acceptedCount.incrementAndGet();
                        if (reqIndex == 1) {
                            firstRequestArrived.countDown();
                        }
                        serverPool.submit(() -> handleRawSseSocket(sock, reqIndex, firstUpstreamClosed, keepServerAlive));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });

            int port = serverSocket.getLocalPort();
            AppProperties p = props(Duration.ofSeconds(2), Duration.ofSeconds(10), 1);
            SsrfGuard guard = new SsrfGuard(p);
            ModelConfigService configService = mock(ModelConfigService.class);
            ModelGateway gateway = new ModelGateway(guard, configService, p, exec);

            ModelTarget target = new ModelTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PERSONAL",
                "interrupt-test",
                "OPENAI",
                ModelProtocol.OPENAI_CHAT,
                "http://127.0.0.1:" + port + "/v1",
                "gpt-4o-mini",
                "sk-interrupt-secret-1234",
                128000,
                4096,
                false,
                null,
                null,
                0.2
            );

            AtomicReference<Throwable> thrown = new AtomicReference<>();
            AtomicBoolean interruptFlagPreserved = new AtomicBoolean(false);
            CountDownLatch workerDone = new CountDownLatch(1);
            Thread worker = new Thread(() -> {
                try {
                    gateway.streamChat(
                        target.ownerUserId(), UUID.randomUUID(), "COPILOT", target,
                        List.of(UserMessage.from("hello")), List.of(), 64, StreamCallbacks.noop()
                    );
                } catch (Throwable t) {
                    thrown.set(t);
                    interruptFlagPreserved.set(Thread.currentThread().isInterrupted());
                } finally {
                    workerDone.countDown();
                }
            });
            worker.start();

            assertThat(firstRequestArrived.await(2, TimeUnit.SECONDS)).isTrue();
            // Give client a moment to finish sending request and begin waiting on done.get()
            Thread.sleep(100);
            worker.interrupt();

            assertThat(workerDone.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(thrown.get())
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNAVAILABLE);
            assertThat(interruptFlagPreserved.get()).isTrue();
            assertThat(firstUpstreamClosed.await(2, TimeUnit.SECONDS))
                .as("Upstream TCP connection must be actively disconnected on thread interrupt")
                .isTrue();

            ChatResult second = gateway.streamChat(
                target.ownerUserId(), UUID.randomUUID(), "COPILOT", target,
                List.of(UserMessage.from("second")), List.of(), 64, StreamCallbacks.noop()
            );
            assertThat(second.aiMessage().text()).isEqualTo("OK");
            keepServerAlive.countDown();
        }
    }

    @Test
    void gatewayMasksApiKeyInLogsAndClientErrorMessages() throws Exception {
        String longKey = "sk-top-secret-key-99999";
        String shortKey = "abc1234";
        AtomicReference<String> currentKeyInBody = new AtomicReference<>(longKey);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            // 400 (not 401) so the JDK keeps the error body available in fixed-length streaming mode.
            String body = "{\"error\":{\"message\":\"Incorrect API key provided: " + currentKeyInBody.get()
                + " (Authorization: Bearer " + currentKeyInBody.get() + ")\"}}";
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();

        Logger gatewayLogger = (Logger) LoggerFactory.getLogger(ModelGateway.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        gatewayLogger.addAppender(appender);

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            int port = server.getAddress().getPort();
            AppProperties p = props(Duration.ofSeconds(2), Duration.ofSeconds(5), 2);
            SsrfGuard guard = new SsrfGuard(p);
            ModelConfigService configService = mock(ModelConfigService.class);
            ModelGateway gateway = new ModelGateway(guard, configService, p, exec);

            ModelTarget longTarget = new ModelTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PERSONAL",
                "mask-test",
                "OPENAI",
                ModelProtocol.OPENAI_CHAT,
                "http://127.0.0.1:" + port + "/v1",
                "gpt-4o-mini",
                longKey,
                128000,
                4096,
                false,
                null,
                null,
                0.2
            );

            assertThatThrownBy(() -> gateway.streamChat(
                longTarget.ownerUserId(), UUID.randomUUID(), "COPILOT", longTarget,
                List.of(UserMessage.from("hi")), List.of(), 64, StreamCallbacks.noop()
            ))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                    .contains("Incorrect API key")
                    .doesNotContain(longKey));

            TestConnectionResult longProbe = gateway.testConnection(longTarget.ownerUserId(), longTarget);
            assertThat(longProbe.ok()).isFalse();
            assertThat(longProbe.error())
                .contains("Incorrect API key")
                .doesNotContain(longKey);

            currentKeyInBody.set(shortKey);
            ModelTarget shortTarget = new ModelTarget(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PERSONAL",
                "short-mask-test",
                "OPENAI",
                ModelProtocol.OPENAI_CHAT,
                "http://127.0.0.1:" + port + "/v1",
                "gpt-4o-mini",
                shortKey,
                128000,
                4096,
                false,
                null,
                null,
                0.2
            );
            TestConnectionResult shortProbe = gateway.testConnection(shortTarget.ownerUserId(), shortTarget);
            assertThat(shortProbe.ok()).isFalse();
            assertThat(shortProbe.error())
                .contains("Incorrect API key")
                .doesNotContain(shortKey);

            List<String> loggedMessages = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
            assertThat(loggedMessages).anySatisfy(msg -> assertThat(msg).contains("LLM call failed"));
            for (String logMsg : loggedMessages) {
                assertThat(logMsg).doesNotContain(longKey).doesNotContain(shortKey);
            }
        } finally {
            gatewayLogger.detachAppender(appender);
            server.stop(0);
        }
    }

    private static ModelConfigRequest modelRequest(String name) {
        return new ModelConfigRequest(
            name,
            "CUSTOM",
            ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:9/v1",
            "gpt-4o-mini",
            "sk-test-secret-1234",
            128000,
            4096,
            "OFF",
            null,
            null,
            0.2,
            null
        );
    }

    private static ModelConfigView modelView(UUID id) {
        return new ModelConfigView(
            id,
            "PERSONAL",
            null,
            "My Model",
            "CUSTOM",
            ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:9/v1",
            "gpt-4o-mini",
            "sk-****1234",
            128000,
            4096,
            "OFF",
            null,
            null,
            0.2,
            Instant.now()
        );
    }

    private static ModelTarget modelTarget(UUID id) {
        return new ModelTarget(
            id,
            UUID.randomUUID(),
            "PERSONAL",
            "My Model",
            "CUSTOM",
            ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:9/v1",
            "gpt-4o-mini",
            "sk-test-secret-1234",
            128000,
            4096,
            false,
            null,
            null,
            0.2
        );
    }

    private static void handleRawSseSocket(
        Socket sock,
        int reqIndex,
        CountDownLatch firstUpstreamClosed,
        CountDownLatch keepServerAlive
    ) {
        try (sock) {
            sock.setSoTimeout(5000);
            drainHttpRequest(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            if (reqIndex == 1) {
                String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.UTF_8));
                out.flush();
                // Wait for client disconnect; read() returns -1 or throws IOException immediately on disconnect
                try {
                    while (!keepServerAlive.await(1, TimeUnit.MILLISECONDS)) {
                        if (sock.getInputStream().read() == -1) {
                            firstUpstreamClosed.countDown();
                            break;
                        }
                    }
                } catch (IOException ex) {
                    firstUpstreamClosed.countDown();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            } else {
                String sse = ""
                    + "data: {\"id\":\"cmpl-2\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"OK\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"id\":\"cmpl-2\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                    + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
                byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
                String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Content-Length: " + payload.length + "\r\n"
                    + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.UTF_8));
                out.write(payload);
                out.flush();
            }
        } catch (IOException ignored) {
            if (reqIndex == 1) {
                firstUpstreamClosed.countDown();
            }
        }
    }

    private static void drainHttpRequest(InputStream rawIn) throws IOException {
        BufferedInputStream in = new BufferedInputStream(rawIn);
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int prev3 = 0;
        int prev2 = 0;
        int prev1 = 0;
        int b;
        while ((b = in.read()) != -1) {
            headerBuf.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                break;
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
        }
        String headers = headerBuf.toString(StandardCharsets.ISO_8859_1);
        int contentLength = 0;
        for (String line : headers.split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                contentLength = Integer.parseInt(line.substring("Content-Length:".length()).trim());
            }
        }
        int remaining = contentLength;
        while (remaining > 0) {
            int read = in.read(new byte[Math.min(remaining, 1024)]);
            if (read == -1) {
                break;
            }
            remaining -= read;
        }
    }
}
