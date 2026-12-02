package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.GlobalExceptionHandler;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.model.LlmProxyController;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.model.SsrfGuard;
import ai.codecraft.redis.RedisStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class LlmProxyBindingAndLimitsTest {

    private static final String RPC_KEY = "test-rpc-key";
    private static final String REAL_API_KEY = "sk-real-secret-never-expose-9999";
    private static final UUID USER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID EXERCISE_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID EXERCISE_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID MODEL_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static AppProperties props(boolean allowLocal) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            allowLocal,
            "admin",
            "admin12345",
            new AppProperties.Sandbox("default@127.0.0.1:9090", RPC_KEY),
            new AppProperties.Proxy(Duration.ofMinutes(15), "proxy-hmac-secret-test"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com/", Duration.ofSeconds(10))
        );
    }

    private static ModelTarget sampleTarget(String baseUrl) {
        return new ModelTarget(
            MODEL_ID,
            USER_ID,
            "PERSONAL",
            "Personal GPT",
            "OPENAI",
            ModelProtocol.OPENAI_CHAT,
            baseUrl,
            "gpt-4.1-mini",
            REAL_API_KEY,
            128000,
            4096,
            false,
            null,
            null,
            0.2
        );
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<InputStream> okStreamResponse(InputStream body) {
        HttpResponse<InputStream> res = mock(HttpResponse.class);
        when(res.statusCode()).thenReturn(200);
        when(res.headers()).thenReturn(HttpHeaders.of(
            Map.of("content-type", List.of("application/json")), (a, b) -> true));
        when(res.body()).thenReturn(body);
        return res;
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse.BodyHandler<InputStream> anyStreamHandler() {
        return any(HttpResponse.BodyHandler.class);
    }

    private static ExerciseService activeExerciseService(UUID exerciseId, String state) {
        ExerciseService exerciseSvc = mock(ExerciseService.class);
        when(exerciseSvc.findStateForOwner(USER_ID, exerciseId)).thenReturn(Optional.ofNullable(state));
        return exerciseSvc;
    }

    private static MockMvc buildMvc(LlmProxyController controller) {
        return MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
    }

    @Test
    void rejectsCrossExerciseTokenReuseAndInvalidBridgeBindingWith403() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props(true);
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = activeExerciseService(EXERCISE_A, "ACTIVE");
        RedisStateService redis = mock(RedisStateService.class);
        HttpClient http = mock(HttpClient.class);

        MockMvc mvc = buildMvc(new LlmProxyController(
            tokenSvc, configSvc, exerciseSvc, redis, new SsrfGuard(p), http, new ObjectMapper(), directExecutor(), p));

        String tokenForA = tokenSvc.issue(USER_ID, EXERCISE_A, MODEL_ID);

        // 1. Valid Go bridge signature for Exercise B + token issued for Exercise A -> 403
        String sigForB = ProxyTokenService.signBridgeExercise(EXERCISE_B.toString(), RPC_KEY);
        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + tokenForA)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_B.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForB)
                .contentType("application/json")
                .content("{\"messages\":[]}"))
            .andExpect(status().isForbidden());

        // 2. Missing X-Proxy-Exercise-Id -> 403
        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + tokenForA)
                .contentType("application/json")
                .content("{\"messages\":[]}"))
            .andExpect(status().isForbidden());

        // 3. Matching X-Proxy-Exercise-Id with forged/missing bridge signature -> 403
        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + tokenForA)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, "forged-sig")
                .contentType("application/json")
                .content("{\"messages\":[]}"))
            .andExpect(status().isForbidden());

        // Independent RFC 2104 HMAC-SHA256 base64url vector verified identically in Go proxy_bridge_test.go
        assertThat(ProxyTokenService.signBridgeExercise(EXERCISE_A.toString(), RPC_KEY))
            .isEqualTo("g8dGMBrt4-L0QRy5gr0_P0ZXoH1z9ZJU-SEQ6iUkKeE");
        assertThat(ProxyTokenService.verifyBridgeExercise(
            EXERCISE_A.toString(), "g8dGMBrt4-L0QRy5gr0_P0ZXoH1z9ZJU-SEQ6iUkKeE", RPC_KEY))
            .isTrue();

        verify(http, never()).send(any(HttpRequest.class), anyStreamHandler());
        verify(redis, never()).checkRateLimit(any(), any(), anyInt(), org.mockito.ArgumentMatchers.anyDouble());
    }

    @Test
    void rejectsNonActiveExerciseStatesWith403() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props(true);
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        RedisStateService redis = mock(RedisStateService.class);
        HttpClient http = mock(HttpClient.class);

        String token = tokenSvc.issue(USER_ID, EXERCISE_A, MODEL_ID);
        String sigForA = ProxyTokenService.signBridgeExercise(EXERCISE_A.toString(), RPC_KEY);

        for (String nonActive : new String[]{"READY", "ENDED", null}) {
            ExerciseService exerciseSvc = activeExerciseService(EXERCISE_A, nonActive);
            MockMvc mvc = buildMvc(new LlmProxyController(
                tokenSvc, configSvc, exerciseSvc, redis, new SsrfGuard(p), http, new ObjectMapper(), directExecutor(), p));

            mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                    .header("Authorization", "Bearer " + token)
                    .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                    .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                    .contentType("application/json")
                    .content("{}"))
                .andExpect(status().isForbidden());
        }

        verify(http, never()).send(any(HttpRequest.class), anyStreamHandler());
    }

    @Test
    void allows20KbAnd20MbBodiesAndRejectsOver32MbWith413AndUsageLog() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props(true);
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = activeExerciseService(EXERCISE_A, "ACTIVE");
        RedisStateService redis = mock(RedisStateService.class);
        HttpClient http = mock(HttpClient.class);

        ModelTarget target = sampleTarget("http://127.0.0.1:11434/v1");
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(target);
        String upstreamJson = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],"
            + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8}}";
        HttpResponse<InputStream> okRes1 = okStreamResponse(
            new ByteArrayInputStream(upstreamJson.getBytes(StandardCharsets.UTF_8)));
        HttpResponse<InputStream> okRes2 = okStreamResponse(
            new ByteArrayInputStream(upstreamJson.getBytes(StandardCharsets.UTF_8)));
        when(http.send(any(HttpRequest.class), anyStreamHandler())).thenReturn(okRes1).thenReturn(okRes2);

        MockMvc mvc = buildMvc(new LlmProxyController(
            tokenSvc, configSvc, exerciseSvc, redis, new SsrfGuard(p), http, new ObjectMapper(), directExecutor(), p));

        String token = tokenSvc.issue(USER_ID, EXERCISE_A, MODEL_ID);
        String sigForA = ProxyTokenService.signBridgeExercise(EXERCISE_A.toString(), RPC_KEY);

        // 20KB (>16KB) passes
        byte[] body20Kb = new byte[20 * 1024];
        MvcResult res20Kb = mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content(body20Kb))
            .andExpect(status().isOk())
            .andReturn();
        assertThat(res20Kb.getResponse().getContentAsString()).doesNotContain(REAL_API_KEY);

        // 20MB (between 16MB and 32MB) passes
        byte[] body20Mb = new byte[20 * 1024 * 1024];
        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content(body20Mb))
            .andExpect(status().isOk());

        // >32MB with explicit Content-Length -> 413 and recorded in llm_usage_logs
        byte[] bodyOver32Mb = new byte[32 * 1024 * 1024 + 1];
        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content(bodyOver32Mb))
            .andExpect(status().isPayloadTooLarge());

        // >32MB chunked (unknown Content-Length == -1) -> 413 via streaming readBoundedBody
        mvc.perform(servletContext -> {
            MockHttpServletRequest req = new MockHttpServletRequest(servletContext, "POST", "/internal/llm-proxy/v1/chat/completions") {
                @Override
                public long getContentLengthLong() {
                    return -1L;
                }
            };
            req.addHeader("Authorization", "Bearer " + token);
            req.addHeader(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString());
            req.addHeader(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA);
            req.setContentType("application/json");
            req.setContent(bodyOver32Mb);
            return req;
        }).andExpect(status().isPayloadTooLarge());

        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(configSvc, times(4)).recordUsage(
            eq(USER_ID), eq(EXERCISE_A), eq("PROXY"), eq(target),
            anyInt(), anyInt(), anyInt(), anyLong(), statusCaptor.capture());
        assertThat(statusCaptor.getAllValues()).containsExactly("OK", "OK", "PAYLOAD_TOO_LARGE", "PAYLOAD_TOO_LARGE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void tokenBucketRateLimitEnforcesO1QuotaReturns429AndRecordsUsage() throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };

        // In-memory faithful executor for single-key Redis TOKEN_BUCKET_SCRIPT
        Map<String, double[]> buckets = new HashMap<>();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            assertThat(keys).hasSize(1);
            String key = keys.getFirst();
            double cap = Double.parseDouble(inv.getArgument(2, String.class));
            double rate = Double.parseDouble(inv.getArgument(3, String.class));
            double nowMs = Double.parseDouble(inv.getArgument(4, String.class));
            double cost = Double.parseDouble(inv.getArgument(5, String.class));
            double[] state = buckets.get(key);
            double tokens;
            if (state == null) {
                tokens = cap;
            } else {
                double elapsed = Math.max(0.0, nowMs - state[1]) / 1000.0;
                tokens = Math.min(cap, state[0] + elapsed * rate);
            }
            if (tokens < cost) {
                buckets.put(key, new double[]{tokens, nowMs});
                return 0L;
            }
            buckets.put(key, new double[]{tokens - cost, nowMs});
            return 1L;
        });

        RedisStateService redisSvc = new RedisStateService(redisTemplate, clock);
        // Drain capacity=2, verify 3rd fails with RATE_LIMITED, advance 1.1s -> refills 1 token -> passes
        redisSvc.checkRateLimit("llm-proxy", "u1", 2, 1.0);
        redisSvc.checkRateLimit("llm-proxy", "u1", 2, 1.0);
        assertThatThrownBy(() -> redisSvc.checkRateLimit("llm-proxy", "u1", 2, 1.0))
            .isInstanceOf(BusinessException.class)
            .extracting(e -> ((BusinessException) e).errorCode())
            .isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(buckets).containsOnlyKeys("cc:rl:llm-proxy:u1");

        now.set(now.get().plusMillis(1100));
        redisSvc.checkRateLimit("llm-proxy", "u1", 2, 1.0);

        // Exhaust proxy controller user bucket (60 capacity) and assert 61st returns 429 and logs usage
        AppProperties p = props(true);
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = activeExerciseService(EXERCISE_A, "ACTIVE");
        HttpClient http = mock(HttpClient.class);
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(sampleTarget("http://127.0.0.1:11434/v1"));

        // Pre-seed bucket at 0 tokens for USER_ID
        buckets.put("cc:rl:llm-proxy:" + USER_ID, new double[]{0.0, clock.millis()});

        MockMvc mvc = buildMvc(new LlmProxyController(
            tokenSvc, configSvc, exerciseSvc, redisSvc, new SsrfGuard(p), http, new ObjectMapper(), directExecutor(), p));

        String token = tokenSvc.issue(USER_ID, EXERCISE_A, MODEL_ID);
        String sigForA = ProxyTokenService.signBridgeExercise(EXERCISE_A.toString(), RPC_KEY);

        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content("{}"))
            .andExpect(status().isTooManyRequests());

        verify(configSvc).recordUsage(
            eq(USER_ID), eq(EXERCISE_A), eq("PROXY"), isNull(), eq(0), eq(0), eq(0), anyLong(), eq("RATE_LIMITED"));
    }

    @Test
    void recordsUsageOnSsrfBlockedAndMidStreamFailureWithoutMarkingOk() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties strictProps = props(false);
        ProxyTokenService tokenSvc = new ProxyTokenService(strictProps, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = activeExerciseService(EXERCISE_A, "ACTIVE");
        RedisStateService redis = mock(RedisStateService.class);
        HttpClient http = mock(HttpClient.class);

        ModelTarget ssrfTarget = sampleTarget("http://169.254.169.254/latest/meta-data");
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(ssrfTarget);

        MockMvc strictMvc = buildMvc(new LlmProxyController(
            tokenSvc, configSvc, exerciseSvc, redis, new SsrfGuard(strictProps),
            http, new ObjectMapper(), directExecutor(), strictProps));

        String token = tokenSvc.issue(USER_ID, EXERCISE_A, MODEL_ID);
        String sigForA = ProxyTokenService.signBridgeExercise(EXERCISE_A.toString(), RPC_KEY);

        strictMvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content("{}"))
            .andExpect(status().isBadRequest());

        verify(configSvc).recordUsage(
            eq(USER_ID), eq(EXERCISE_A), eq("PROXY"), eq(ssrfTarget), eq(0), eq(0), eq(0), anyLong(), eq("SSRF_BLOCKED"));

        // Mid-stream failure after HTTP 200 first chunk must NOT record "OK"
        AppProperties localProps = props(true);
        ModelConfigService streamConfigSvc = mock(ModelConfigService.class);
        ModelTarget okTarget = sampleTarget("http://127.0.0.1:11434/v1");
        when(streamConfigSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(okTarget);

        InputStream failingStream = new InputStream() {
            private boolean sentChunk;
            @Override
            public int read() throws IOException {
                if (!sentChunk) {
                    sentChunk = true;
                    return 'a';
                }
                throw new IOException("upstream reset mid-stream");
            }
        };
        HttpResponse<InputStream> streamRes = okStreamResponse(failingStream);
        when(http.send(any(HttpRequest.class), anyStreamHandler())).thenReturn(streamRes);

        MockMvc localMvc = buildMvc(new LlmProxyController(
            tokenSvc, streamConfigSvc, exerciseSvc, redis, new SsrfGuard(localProps),
            http, new ObjectMapper(), directExecutor(), localProps));

        localMvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content("{}"))
            .andExpect(status().isOk());

        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(streamConfigSvc).recordUsage(
            eq(USER_ID), eq(EXERCISE_A), eq("PROXY"), eq(okTarget),
            anyInt(), anyInt(), anyInt(), anyLong(), statusCaptor.capture());
        assertThat(statusCaptor.getValue()).isEqualTo("STREAM_ERROR").isNotEqualTo("OK");

        // Stream failure before first chunk -> 502 MODEL_UNAVAILABLE and still recorded as STREAM_ERROR
        InputStream immediateFailStream = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("upstream closed before first byte");
            }
        };
        HttpResponse<InputStream> immediateRes = okStreamResponse(immediateFailStream);
        when(http.send(any(HttpRequest.class), anyStreamHandler())).thenReturn(immediateRes);
        localMvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content("{}"))
            .andExpect(status().isBadGateway());

        ArgumentCaptor<String> statusCaptor2 = ArgumentCaptor.forClass(String.class);
        verify(streamConfigSvc, times(2)).recordUsage(
            eq(USER_ID), eq(EXERCISE_A), eq("PROXY"), eq(okTarget),
            anyInt(), anyInt(), anyInt(), anyLong(), statusCaptor2.capture());
        assertThat(statusCaptor2.getAllValues()).containsExactly("STREAM_ERROR", "STREAM_ERROR");
    }

    @Test
    void isolatesUsageDbFailureWithoutAffectingProxyResponse() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AppProperties p = props(true);
        ProxyTokenService tokenSvc = new ProxyTokenService(p, clock);
        ModelConfigService configSvc = mock(ModelConfigService.class);
        ExerciseService exerciseSvc = activeExerciseService(EXERCISE_A, "ACTIVE");
        RedisStateService redis = mock(RedisStateService.class);
        HttpClient http = mock(HttpClient.class);

        ModelTarget target = sampleTarget("http://127.0.0.1:11434/v1");
        when(configSvc.resolvePersonal(USER_ID, MODEL_ID)).thenReturn(target);
        doThrow(new RuntimeException("simulated postgres outage"))
            .when(configSvc).recordUsage(any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), anyLong(), any());

        String responseBody = "{\"id\":\"resp-1\",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}";
        HttpResponse<InputStream> okRes = okStreamResponse(
            new ByteArrayInputStream(responseBody.getBytes(StandardCharsets.UTF_8)));
        when(http.send(any(HttpRequest.class), anyStreamHandler())).thenReturn(okRes);

        MockMvc mvc = buildMvc(new LlmProxyController(
            tokenSvc, configSvc, exerciseSvc, redis, new SsrfGuard(p), http, new ObjectMapper(), directExecutor(), p));

        String token = tokenSvc.issue(USER_ID, EXERCISE_A, MODEL_ID);
        String sigForA = ProxyTokenService.signBridgeExercise(EXERCISE_A.toString(), RPC_KEY);

        mvc.perform(post("/internal/llm-proxy/v1/chat/completions")
                .header("Authorization", "Bearer " + token)
                .header(ProxyTokenService.BRIDGE_EXERCISE_HEADER, EXERCISE_A.toString())
                .header(ProxyTokenService.BRIDGE_SIGNATURE_HEADER, sigForA)
                .contentType("application/json")
                .content("{\"model\":\"gpt-4.1-mini\"}"))
            .andExpect(status().isOk())
            .andExpect(content().string(responseBody));

        verify(configSvc).recordUsage(
            eq(USER_ID), eq(EXERCISE_A), eq("PROXY"), eq(target), eq(10), eq(0), eq(5), anyLong(), eq("OK"));
    }
}
