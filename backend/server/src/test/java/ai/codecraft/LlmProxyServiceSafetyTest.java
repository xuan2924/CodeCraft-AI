package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.GlobalExceptionHandler;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.model.LlmProxyController;
import ai.codecraft.model.LlmProxyService;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.model.SsrfGuard;
import ai.codecraft.redis.RedisStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class LlmProxyServiceSafetyTest {
    private static final String PROXY_SECRET = "proxy-hmac-secret-test";

    private static AppProperties props() {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            true,
            "admin",
            "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", "test-rpc-key"),
            new AppProperties.Proxy(Duration.ofMinutes(15), PROXY_SECRET),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10))
        );
    }

    private static String signRawPayload(String rawPayload) throws Exception {
        String encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(rawPayload.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(PROXY_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        return encoded + "." + sig;
    }

    @Test
    void proxyTokenVerifyNormalizesMalformedUuidAndPayloadToUnauthorized() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        ProxyTokenService tokenSvc = new ProxyTokenService(props(), clock);
        long futureExp = clock.millis() + 60_000L;

        List<String> malformedPayloads = List.of(
            "not-a-uuid|11111111-1111-1111-1111-111111111111|22222222-2222-2222-2222-222222222222|" + futureExp,
            "11111111-1111-1111-1111-111111111111|bad-ex|22222222-2222-2222-2222-222222222222|" + futureExp,
            "11111111-1111-1111-1111-111111111111|22222222-2222-2222-2222-222222222222|bad-model|" + futureExp,
            "11111111-1111-1111-1111-111111111111|22222222-2222-2222-2222-222222222222|33333333-3333-3333-3333-333333333333|not-a-number",
            "11111111-1111-1111-1111-111111111111|22222222-2222-2222-2222-222222222222|33333333-3333-3333-3333-333333333333|",
            "only-three|parts|here",
            "a|b|c|d|e"
        );

        for (String payload : malformedPayloads) {
            String signed = signRawPayload(payload);
            assertThatThrownBy(() -> tokenSvc.verify(signed))
                .as("Malformed payload '%s' must map to UNAUTHORIZED", payload)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
        }

        // Non-canonical short UUID segment must also be rejected as UNAUTHORIZED
        String shortUuid = signRawPayload("1-1-1-1-1|11111111-1111-1111-1111-111111111111|22222222-2222-2222-2222-222222222222|" + futureExp);
        assertThatThrownBy(() -> tokenSvc.verify(shortUuid))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.UNAUTHORIZED);

        // Multiple dots or blank tokens
        for (String badToken : new String[]{null, "", "   ", "abc", "a.b.c"}) {
            assertThatThrownBy(() -> tokenSvc.verify(badToken))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void allowRateLimitDistinguishesRedisUnavailableFromGenuineRateLimit() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisStateService redisSvc = new RedisStateService(redisTemplate, clock);

        // 1. Redis connection error -> SERVICE_UNAVAILABLE (503), NOT RATE_LIMITED (429)
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
            .thenThrow(new RedisConnectionFailureException("redis down"));
        assertThatThrownBy(() -> redisSvc.allowRateLimit("llm-proxy", "u1", 10, 1.0))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
        assertThatThrownBy(() -> redisSvc.checkRateLimit("llm-proxy", "u1", 10, 1.0))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);

        // 2. Null script result -> SERVICE_UNAVAILABLE (503)
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
            .thenReturn(null);
        assertThatThrownBy(() -> redisSvc.allowRateLimit("llm-proxy", "u1", 10, 1.0))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);

        // 3. Genuine quota exhaustion (0L) -> allowRateLimit=false, checkRateLimit=RATE_LIMITED (429)
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
            .thenReturn(0L);
        assertThat(redisSvc.allowRateLimit("llm-proxy", "u1", 10, 1.0)).isFalse();
        assertThatThrownBy(() -> redisSvc.checkRateLimit("llm-proxy", "u1", 10, 1.0))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.RATE_LIMITED);

        // 4. Allowed (1L) -> allowRateLimit=true, checkRateLimit passes
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
            .thenReturn(1L);
        assertThat(redisSvc.allowRateLimit("llm-proxy", "u1", 10, 1.0)).isTrue();
        redisSvc.checkRateLimit("llm-proxy", "u1", 10, 1.0);
    }

    private static final UUID USER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID EXERCISE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID MODEL_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static ModelTarget localTarget() {
        return new ModelTarget(
            MODEL_ID,
            USER_ID,
            "PERSONAL",
            "local-llm",
            "OPENAI",
            ModelProtocol.OPENAI_CHAT,
            "http://127.0.0.1:11434/v1",
            "gpt-4.1-mini",
            "sk-real-secret-never-expose",
            128000,
            4096,
            false,
            null,
            null,
            0.2
        );
    }

    private static MockHttpServletRequest validProxyRequest(ProxyTokenService tokenSvc) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/internal/llm-proxy/v1/chat/completions");
        req.addHeader("Authorization", "Bearer " + tokenSvc.issue(USER_ID, EXERCISE_ID, MODEL_ID));
        req.addHeader(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_ID.toString());
        req.addHeader(
            ProxyTokenService.BRIDGE_SIGNATURE_HEADER,
            ProxyTokenService.signBridgeExercise(EXERCISE_ID.toString(), "test-rpc-key")
        );
        req.setContentType("application/json");
        req.setContent("{\"model\":\"gpt-4.1-mini\"}".getBytes(StandardCharsets.UTF_8));
        return req;
    }

    @Test
    void postCommitFailureNeverThrowsBusinessExceptionOrTriggersGlobalHandlerConflict() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props();
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = mock(ExerciseService.class);
        when(exerciseSvc.findStateForOwner(USER_ID, EXERCISE_ID)).thenReturn(Optional.of("ACTIVE"));
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(localTarget());
        RedisStateService redis = mock(RedisStateService.class);
        SsrfGuard ssrfGuard = spy(new SsrfGuard(p));

        // Upstream sends first chunk (committing response), then throws BusinessException from stream read
        InputStream postCommitBusinessBoom = new InputStream() {
            private boolean sentFirst;
            @Override
            public int read() {
                if (!sentFirst) {
                    sentFirst = true;
                    return 'x';
                }
                throw new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "simulated post-commit failure");
            }
            @Override
            public int read(byte[] b, int off, int len) {
                if (!sentFirst) {
                    sentFirst = true;
                    b[off] = 'x';
                    return 1;
                }
                throw new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "simulated post-commit failure");
            }
        };
        HttpURLConnection conn = mock(HttpURLConnection.class);
        when(conn.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
        when(conn.getResponseCode()).thenReturn(200);
        when(conn.getHeaderFields()).thenReturn(Map.of("content-type", List.of("text/event-stream")));
        when(conn.getInputStream()).thenReturn(postCommitBusinessBoom);
        doReturn(conn).when(ssrfGuard).openPinnedConnection(any(), any(), any(), any());

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            LlmProxyService service = new LlmProxyService(
                tokenSvc, configSvc, exerciseSvc, redis, ssrfGuard, new ObjectMapper(), exec, p);
            LlmProxyController controller = new LlmProxyController(service);
            MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

            MockHttpServletRequest req = validProxyRequest(tokenSvc);
            mvc.perform(servletContext -> req)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("x"));

            verify(conn).disconnect();
        }
    }

    @Test
    void clientDisconnectCancelsUpstreamImmediatelyDuringTtfbWaitAndStreamingRead() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props();
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = mock(ExerciseService.class);
        when(exerciseSvc.findStateForOwner(USER_ID, EXERCISE_ID)).thenReturn(Optional.of("ACTIVE"));
        ModelTarget target = localTarget();
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(target);
        RedisStateService redis = mock(RedisStateService.class);
        SsrfGuard ssrfGuard = spy(new SsrfGuard(p));

        // 1. TTFB wait: getResponseCode() blocks until disconnect() is called
        CountDownLatch ttfbEntered = new CountDownLatch(1);
        CountDownLatch ttfbDisconnected = new CountDownLatch(1);
        HttpURLConnection ttfbConn = mock(HttpURLConnection.class);
        when(ttfbConn.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
        doAnswer(inv -> {
            ttfbDisconnected.countDown();
            return null;
        }).when(ttfbConn).disconnect();
        when(ttfbConn.getResponseCode()).thenAnswer(inv -> {
            ttfbEntered.countDown();
            if (!ttfbDisconnected.await(5, TimeUnit.SECONDS)) {
                throw new IOException("timed out waiting for disconnect");
            }
            throw new IOException("Socket closed");
        });

        // 2. Streaming read: downstream OutputStream.write throws IOException on 2nd chunk -> disconnect before in.close()
        AtomicBoolean disconnectedBeforeClose = new AtomicBoolean(false);
        AtomicBoolean connDisconnected = new AtomicBoolean(false);
        InputStream streamBody = new InputStream() {
            private int chunk;
            @Override
            public int read() {
                if (chunk++ < 2) {
                    return 'a';
                }
                return -1;
            }
            @Override
            public int read(byte[] b, int off, int len) {
                if (chunk++ < 2) {
                    b[off] = 'a';
                    return 1;
                }
                return -1;
            }
            @Override
            public void close() {
                disconnectedBeforeClose.set(connDisconnected.get());
            }
        };
        HttpURLConnection streamConn = mock(HttpURLConnection.class);
        when(streamConn.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
        when(streamConn.getResponseCode()).thenReturn(200);
        when(streamConn.getHeaderFields()).thenReturn(Map.of("content-type", List.of("text/event-stream")));
        when(streamConn.getInputStream()).thenReturn(streamBody);
        doAnswer(inv -> {
            connDisconnected.set(true);
            return null;
        }).when(streamConn).disconnect();

        doReturn(ttfbConn, streamConn).when(ssrfGuard).openPinnedConnection(any(), any(), any(), any());

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            LlmProxyService service = new LlmProxyService(
                tokenSvc, configSvc, exerciseSvc, redis, ssrfGuard, new ObjectMapper(), exec, p);

            // Case 1: TTFB disconnect via CompletableFuture signal
            CompletableFuture<Void> disconnectSignal = new CompletableFuture<>();
            MockHttpServletRequest ttfbReq = validProxyRequest(tokenSvc);
            MockHttpServletResponse ttfbRes = new MockHttpServletResponse();
            CompletableFuture<Void> callFuture = CompletableFuture.runAsync(() -> {
                try {
                    service.forward(ttfbReq, ttfbRes, disconnectSignal);
                } catch (IOException ex) {
                    throw new RuntimeException(ex);
                }
            }, exec);

            assertThat(ttfbEntered.await(2, TimeUnit.SECONDS)).isTrue();
            disconnectSignal.complete(null);
            assertThat(ttfbDisconnected.await(1, TimeUnit.SECONDS)).isTrue();
            callFuture.get(2, TimeUnit.SECONDS);

            // Case 2: Downstream client abort during streaming body write
            MockHttpServletRequest streamReq = validProxyRequest(tokenSvc);
            MockHttpServletResponse brokenRes = new MockHttpServletResponse() {
                private int writes;
                @Override
                public ServletOutputStream getOutputStream() {
                    return new ServletOutputStream() {
                        @Override public boolean isReady() { return true; }
                        @Override public void setWriteListener(WriteListener listener) {}
                        @Override public void write(int b) throws IOException {
                            write(new byte[]{(byte) b}, 0, 1);
                        }
                        @Override public void write(byte[] b, int off, int len) throws IOException {
                            if (++writes >= 2) {
                                throw new IOException("Broken pipe");
                            }
                        }
                    };
                }
            };
            service.forward(streamReq, brokenRes);
            assertThat(disconnectedBeforeClose.get())
                .as("Upstream connection must be disconnected before InputStream.close() drains keep-alive body")
                .isTrue();

            // Case 3: Mid-stream blocked read between chunks cancelled by disconnectSignal
            CountDownLatch secondReadEntered = new CountDownLatch(1);
            CountDownLatch midStreamDisconnected = new CountDownLatch(1);
            InputStream pausedStream = new InputStream() {
                private int reads;
                @Override
                public int read() throws IOException {
                    if (reads++ == 0) {
                        return 'z';
                    }
                    return waitForDisconnect();
                }
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (reads++ == 0) {
                        b[off] = 'z';
                        return 1;
                    }
                    return waitForDisconnect();
                }
                private int waitForDisconnect() throws IOException {
                    secondReadEntered.countDown();
                    try {
                        if (!midStreamDisconnected.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("timed out");
                        }
                    } catch (InterruptedException ex) {
                        throw new IOException("interrupted", ex);
                    }
                    throw new IOException("Socket closed");
                }
            };
            HttpURLConnection pausedConn = mock(HttpURLConnection.class);
            when(pausedConn.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
            when(pausedConn.getResponseCode()).thenReturn(200);
            when(pausedConn.getHeaderFields()).thenReturn(Map.of("content-type", List.of("text/event-stream")));
            when(pausedConn.getInputStream()).thenReturn(pausedStream);
            doAnswer(inv -> {
                midStreamDisconnected.countDown();
                return null;
            }).when(pausedConn).disconnect();
            doReturn(pausedConn).when(ssrfGuard).openPinnedConnection(any(), any(), any(), any());

            CompletableFuture<Void> streamDisconnect = new CompletableFuture<>();
            MockHttpServletResponse pausedRes = new MockHttpServletResponse();
            CompletableFuture<Void> streamFuture = CompletableFuture.runAsync(() -> {
                try {
                    service.forward(validProxyRequest(tokenSvc), pausedRes, streamDisconnect);
                } catch (IOException ex) {
                    throw new RuntimeException(ex);
                }
            }, exec);

            assertThat(secondReadEntered.await(2, TimeUnit.SECONDS)).isTrue();
            streamDisconnect.complete(null);
            assertThat(midStreamDisconnected.await(1, TimeUnit.SECONDS)).isTrue();
            streamFuture.get(2, TimeUnit.SECONDS);
            assertThat(pausedRes.getContentAsString()).isEqualTo("z");

            verify(configSvc, timeout(1000).times(3)).recordUsage(
                eq(USER_ID), eq(EXERCISE_ID), eq("PROXY"), eq(target),
                anyInt(), anyInt(), anyInt(), anyLong(), eq("CLIENT_DISCONNECTED"));
        }
    }

    @Test
    void asyncUsageLoggingIsBoundedByMaxConcurrency() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props();
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = mock(ExerciseService.class);
        when(exerciseSvc.findStateForOwner(USER_ID, EXERCISE_ID)).thenReturn(Optional.of("ACTIVE"));
        ModelTarget target = localTarget();
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(target);
        RedisStateService redis = mock(RedisStateService.class);
        SsrfGuard ssrfGuard = spy(new SsrfGuard(p));

        doAnswer(inv -> {
            HttpURLConnection c = mock(HttpURLConnection.class);
            when(c.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
            when(c.getResponseCode()).thenReturn(200);
            when(c.getHeaderFields()).thenReturn(Map.of("content-type", List.of("application/json")));
            when(c.getInputStream()).thenReturn(new ByteArrayInputStream("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));
            return c;
        }).when(ssrfGuard).openPinnedConnection(any(), any(), any(), any());

        AtomicInteger activeWrites = new AtomicInteger();
        AtomicInteger maxObservedWrites = new AtomicInteger();
        CountDownLatch twoWritesStarted = new CountDownLatch(2);
        CountDownLatch releaseWrites = new CountDownLatch(1);
        CountDownLatch sixthCompleted = new CountDownLatch(1);

        doAnswer(inv -> {
            int cur = activeWrites.incrementAndGet();
            maxObservedWrites.accumulateAndGet(cur, Math::max);
            twoWritesStarted.countDown();
            if (releaseWrites.getCount() > 0) {
                releaseWrites.await(5, TimeUnit.SECONDS);
            } else {
                sixthCompleted.countDown();
            }
            activeWrites.decrementAndGet();
            return null;
        }).when(configSvc).recordUsage(any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), anyLong(), any());

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            LlmProxyService service = new LlmProxyService(
                tokenSvc, configSvc, exerciseSvc, redis, ssrfGuard, new ObjectMapper(), exec, p, 2);

            for (int i = 0; i < 5; i++) {
                MockHttpServletResponse res = new MockHttpServletResponse();
                service.forward(validProxyRequest(tokenSvc), res);
                assertThat(res.getStatus()).isEqualTo(200);
            }

            assertThat(twoWritesStarted.await(2, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50);
            assertThat(maxObservedWrites.get()).isLessThanOrEqualTo(2);

            releaseWrites.countDown();
            // Wait briefly for the 2 in-flight tasks to release permits
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (activeWrites.get() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }

            MockHttpServletResponse sixthRes = new MockHttpServletResponse();
            service.forward(validProxyRequest(tokenSvc), sixthRes);
            assertThat(sixthRes.getStatus()).isEqualTo(200);
            assertThat(sixthCompleted.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }
}
