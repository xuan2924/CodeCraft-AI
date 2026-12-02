package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.redis.RedisStateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Zero-key high-speed Host LLM Proxy for sandbox dev containers.
 * Containers hold only a short-lived HMAC token; real API keys never enter Docker.
 * Enforces Go-bridge exercise binding + ACTIVE exercise check, 32MB body cap,
 * O(1) Redis Token Bucket rate limiting, and usage logging on all success/failure paths.
 */
@RestController
public class LlmProxyController {
    public static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(LlmProxyController.class);
    private static final int USAGE_SNIFF_LIMIT = 64 * 1024;
    private static final Set<String> PASS_RESPONSE_HEADERS = Set.of(
        "content-type", "cache-control", "x-request-id", "openai-processing-ms", "anthropic-ratelimit-requests-remaining"
    );

    private final ProxyTokenService tokenService;
    private final ModelConfigService configService;
    private final ExerciseService exerciseService;
    private final RedisStateService redis;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper mapper;
    private final ExecutorService virtualExecutor;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final String rpcKey;

    public LlmProxyController(
        ProxyTokenService tokenService,
        ModelConfigService configService,
        ExerciseService exerciseService,
        RedisStateService redis,
        SsrfGuard ssrfGuard,
        ObjectMapper mapper,
        ExecutorService virtualExecutor,
        AppProperties properties
    ) {
        this.tokenService = tokenService;
        this.configService = configService;
        this.exerciseService = exerciseService;
        this.redis = redis;
        this.ssrfGuard = ssrfGuard;
        this.mapper = mapper;
        this.virtualExecutor = virtualExecutor;
        this.connectTimeout = properties.llm() != null && properties.llm().connectTimeout() != null
            ? properties.llm().connectTimeout()
            : Duration.ofSeconds(15);
        this.readTimeout = properties.llm() != null && properties.llm().readTimeout() != null
            ? properties.llm().readTimeout()
            : Duration.ofSeconds(120);
        this.rpcKey = properties.sandbox() != null && properties.sandbox().rpcKey() != null
            ? properties.sandbox().rpcKey()
            : "";
    }

    @RequestMapping("/internal/llm-proxy/**")
    public void forward(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String token = extractProxyToken(req);
        ProxyTokenService.Claims claims = tokenService.verify(token);
        verifyExerciseBindingAndActive(req, claims);

        long startNanos = System.nanoTime();
        ModelTarget target = null;
        String usageStatus = null;
        ByteArrayOutputStream tailCapture = new ByteArrayOutputStream();
        HttpURLConnection conn = null;
        try {
            redis.checkRateLimit("llm-proxy", claims.userId().toString(), 60, 1.0);
            target = configService.resolvePersonal(claims.userId(), claims.modelConfigId());
            SsrfGuard.ValidatedEndpoint endpoint = ssrfGuard.validateAndResolve(target.baseUrl());
            URI upstreamUri = buildUpstreamUri(endpoint.uri(), req.getRequestURI(), req.getQueryString());

            byte[] body = readBoundedBody(req);
            conn = ssrfGuard.openPinnedConnection(endpoint, upstreamUri, connectTimeout, readTimeout);
            String method = req.getMethod();
            conn.setRequestMethod(method);

            String contentType = req.getContentType();
            conn.setRequestProperty(
                "Content-Type",
                contentType == null || contentType.isBlank() ? "application/json" : contentType
            );
            String accept = req.getHeader("Accept");
            if (accept != null && !accept.isBlank()) {
                conn.setRequestProperty("Accept", accept);
            }
            if (target.protocol() == ModelProtocol.ANTHROPIC) {
                conn.setRequestProperty("x-api-key", target.apiKey());
                String ver = req.getHeader("anthropic-version");
                conn.setRequestProperty("anthropic-version", ver == null || ver.isBlank() ? "2023-06-01" : ver);
            } else {
                conn.setRequestProperty("Authorization", "Bearer " + target.apiKey());
            }

            if (body.length > 0) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body);
                }
            } else if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(0);
            }

            int statusCode = conn.getResponseCode();
            res.setStatus(statusCode);
            conn.getHeaderFields().forEach((name, values) -> {
                if (name != null && PASS_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                    && values != null && !values.isEmpty()) {
                    res.setHeader(name, values.getFirst());
                }
            });
            boolean streamingStarted = false;
            try {
                InputStream stream = statusCode >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (stream != null) {
                    try (InputStream in = stream; OutputStream out = res.getOutputStream()) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            streamingStarted = true;
                            out.write(buf, 0, n);
                            out.flush();
                            appendTail(tailCapture, buf, n);
                        }
                    }
                } else {
                    conn.disconnect();
                }
                usageStatus = statusCode >= 200 && statusCode < 300 ? "OK" : "HTTP_" + statusCode;
            } catch (IOException ex) {
                conn.disconnect();
                usageStatus = "STREAM_ERROR";
                LOG.warn("LLM proxy stream failed for {}: {}", target.modelId(), ex.getMessage());
                if (!streamingStarted && !res.isCommitted()) {
                    throw new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "Upstream LLM proxy stream failed");
                }
            }
        } catch (BusinessException ex) {
            if (conn != null) {
                conn.disconnect();
            }
            if (usageStatus == null) {
                usageStatus = ex.errorCode().code();
            }
            throw ex;
        } catch (Exception ex) {
            if (conn != null) {
                conn.disconnect();
            }
            if (usageStatus == null) {
                usageStatus = "UPSTREAM_ERROR";
            }
            String modelName = target != null ? target.modelId() : "unknown";
            LOG.warn("LLM proxy upstream failure for {}: {}", modelName, ex.getMessage());
            if (!res.isCommitted()) {
                throw new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "Upstream LLM proxy request failed");
            }
        } finally {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            ModelTarget recordedTarget = target;
            String finalStatus = usageStatus != null ? usageStatus : "ERROR";
            byte[] captured = tailCapture.toByteArray();
            try {
                virtualExecutor.execute(() -> recordProxyUsage(claims, recordedTarget, captured, latencyMs, finalStatus));
            } catch (Exception ex) {
                LOG.debug("Proxy usage log scheduling skipped: {}", ex.getMessage());
            }
        }
    }

    private void verifyExerciseBindingAndActive(HttpServletRequest req, ProxyTokenService.Claims claims) {
        String sourceExerciseHeader = req.getHeader(ProxyTokenService.BRIDGE_EXERCISE_HEADER);
        if (sourceExerciseHeader == null || sourceExerciseHeader.isBlank()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Missing proxy exercise binding");
        }
        String bridgeSig = req.getHeader(ProxyTokenService.BRIDGE_SIGNATURE_HEADER);
        if (!ProxyTokenService.verifyBridgeExercise(sourceExerciseHeader, bridgeSig, rpcKey)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Invalid proxy bridge signature");
        }
        UUID sourceExerciseId;
        try {
            sourceExerciseId = UUID.fromString(sourceExerciseHeader.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Invalid proxy exercise binding");
        }
        if (!sourceExerciseId.equals(claims.exerciseId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Proxy token cannot be used across exercises");
        }
        String state = exerciseService.findStateForOwner(claims.userId(), claims.exerciseId()).orElse(null);
        if (!"ACTIVE".equals(state)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Exercise is not ACTIVE");
        }
    }

    private String extractProxyToken(HttpServletRequest req) {
        String auth = req.getHeader("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        String apiKey = req.getHeader("x-api-key");
        if (apiKey != null && !apiKey.isBlank()) {
            return apiKey.trim();
        }
        throw new BusinessException(ErrorCode.UNAUTHORIZED, "Missing proxy credentials");
    }

    private URI buildUpstreamUri(URI baseUri, String requestUri, String query) {
        String prefix = "/internal/llm-proxy";
        String suffix = requestUri.startsWith(prefix) ? requestUri.substring(prefix.length()) : requestUri;
        if (suffix.contains("..")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid proxy path");
        }
        String basePath = baseUri.getPath() == null ? "" : baseUri.getPath().replaceAll("/+$", "");
        // Avoid duplicating /v1 when client sends /v1/chat/completions and baseUrl already ends with /v1
        if (basePath.endsWith("/v1") && suffix.startsWith("/v1/")) {
            suffix = suffix.substring(3);
        }
        String full = baseUri.getScheme() + "://" + baseUri.getRawAuthority() + basePath + suffix;
        if (query != null && !query.isBlank()) {
            full += "?" + query;
        }
        return URI.create(full);
    }

    private byte[] readBoundedBody(HttpServletRequest req) throws IOException {
        long contentLength = req.getContentLengthLong();
        if (contentLength > MAX_BODY_BYTES) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE, "Proxy request body exceeds 32MB");
        }
        try (InputStream in = req.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE, "Proxy request body exceeds 32MB");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void appendTail(ByteArrayOutputStream tail, byte[] buf, int len) {
        if (tail.size() + len <= USAGE_SNIFF_LIMIT) {
            tail.write(buf, 0, len);
        } else {
            byte[] prev = tail.toByteArray();
            tail.reset();
            int keep = Math.max(0, USAGE_SNIFF_LIMIT - len);
            if (keep > 0 && prev.length > 0) {
                tail.write(prev, Math.max(0, prev.length - keep), Math.min(keep, prev.length));
            }
            int writeLen = Math.min(len, USAGE_SNIFF_LIMIT);
            tail.write(buf, len - writeLen, writeLen);
        }
    }

    private void recordProxyUsage(
        ProxyTokenService.Claims claims,
        ModelTarget target,
        byte[] captured,
        long latencyMs,
        String status
    ) {
        int inTok = 0;
        int outTok = 0;
        int cachedTok = 0;
        try {
            String text = new String(captured, StandardCharsets.UTF_8);
            int idx = text.lastIndexOf("\"usage\"");
            if (idx >= 0) {
                int start = text.lastIndexOf('{', idx);
                if (start >= 0) {
                    JsonNode root = mapper.readTree(text.substring(start));
                    JsonNode usage = root.has("usage") ? root.get("usage") : root;
                    inTok = firstInt(usage, "prompt_tokens", "input_tokens");
                    outTok = firstInt(usage, "completion_tokens", "output_tokens");
                    if (usage.has("prompt_tokens_details")) {
                        cachedTok = firstInt(usage.get("prompt_tokens_details"), "cached_tokens");
                    } else if (usage.has("cache_read_input_tokens")) {
                        cachedTok = usage.get("cache_read_input_tokens").asInt(0);
                    }
                }
            }
        } catch (Exception ignored) {
            // Usage extraction is best-effort for raw proxy streams
        }
        try {
            configService.recordUsage(
                claims.userId(), claims.exerciseId(), "PROXY", target, inTok, cachedTok, outTok, latencyMs, status);
        } catch (Exception ex) {
            LOG.debug("Proxy usage log write skipped: {}", ex.getMessage());
        }
    }

    private static int firstInt(JsonNode node, String... fields) {
        for (String f : fields) {
            if (node != null && node.has(f) && node.get(f).isNumber()) {
                return node.get(f).asInt(0);
            }
        }
        return 0;
    }
}
