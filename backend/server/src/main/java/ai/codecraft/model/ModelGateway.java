package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.StreamCallbacks;
import ai.codecraft.model.ModelDtos.TestConnectionResult;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventListenerUtils;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.NOPLogger;
import org.springframework.stereotype.Service;

/**
 * Multi-protocol streaming LLM gateway using SSRF-validated, DNS-pinned HTTP/HTTPS connections.
 * Prevents DNS rebinding TOCTOU, disables redirects and blind POST retries on timeout, and records token usage.
 */
@Service
public class ModelGateway {
    private static final Logger LOG = LoggerFactory.getLogger(ModelGateway.class);

    private final SsrfGuard ssrfGuard;
    private final ModelConfigService configService;
    private final ExecutorService virtualExecutor;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final Semaphore concurrencyGate;

    public ModelGateway(SsrfGuard ssrfGuard, ModelConfigService configService,
                        AppProperties properties, ExecutorService virtualExecutor) {
        this.ssrfGuard = ssrfGuard;
        this.configService = configService;
        this.virtualExecutor = virtualExecutor;
        var llm = properties.llm();
        this.connectTimeout = llm != null && llm.connectTimeout() != null ? llm.connectTimeout() : Duration.ofSeconds(15);
        this.readTimeout = llm != null && llm.readTimeout() != null ? llm.readTimeout() : Duration.ofSeconds(120);
        int maxConc = llm != null && llm.maxConcurrent() > 0 ? llm.maxConcurrent() : 16;
        this.concurrencyGate = new Semaphore(maxConc);
    }

    public ChatResult streamChat(
        UUID userId,
        UUID exerciseId,
        String source,
        ModelTarget target,
        List<ChatMessage> messages,
        List<ToolSpecification> tools,
        Integer maxOutputOverride,
        StreamCallbacks callbacks
    ) {
        StreamCallbacks cb = callbacks == null ? StreamCallbacks.noop() : callbacks;
        int maxOut = maxOutputOverride != null ? Math.min(maxOutputOverride, target.maxOutputTokens()) : target.maxOutputTokens();
        StreamingChatModel client = buildClient(target, maxOut);

        ChatRequest.Builder reqBuilder = ChatRequest.builder().messages(messages);
        if (tools != null && !tools.isEmpty()) {
            reqBuilder.toolSpecifications(tools);
        }

        if (!acquirePermit()) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "Too many concurrent LLM requests");
        }
        long startNanos = System.nanoTime();
        AtomicLong firstTokenMs = new AtomicLong(-1L);
        CompletableFuture<ChatResponse> done = new CompletableFuture<>();
        try {
            client.chat(reqBuilder.build(), new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    markFirstToken(startNanos, firstTokenMs);
                    if (partialResponse != null && !partialResponse.isEmpty()) {
                        cb.onTextDelta().accept(partialResponse);
                    }
                }

                @Override
                public void onPartialThinking(PartialThinking partialThinking) {
                    markFirstToken(startNanos, firstTokenMs);
                    if (partialThinking != null && partialThinking.text() != null && !partialThinking.text().isEmpty()) {
                        cb.onThinkingDelta().accept(partialThinking.text());
                    }
                }

                @Override
                public void onPartialToolCall(PartialToolCall partialToolCall) {
                    markFirstToken(startNanos, firstTokenMs);
                    if (partialToolCall != null && partialToolCall.partialArguments() != null) {
                        cb.onToolDelta().accept(partialToolCall.partialArguments());
                    }
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {
                    done.complete(response);
                }

                @Override
                public void onError(Throwable error) {
                    done.completeExceptionally(error);
                }
            });

            ChatResponse response = done.get(readTimeout.toMillis(), TimeUnit.MILLISECONDS);
            long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            long ttftMs = firstTokenMs.get() < 0 ? totalMs : firstTokenMs.get();

            if (response.finishReason() == FinishReason.LENGTH) {
                recordQuietly(userId, exerciseId, source, target, response.tokenUsage(), totalMs, "LENGTH_LIMIT");
                throw new BusinessException(ErrorCode.MODEL_OUTPUT_LIMIT, "Model output reached max token limit");
            }
            TokenUsage u = response.tokenUsage();
            int inTok = u != null && u.inputTokenCount() != null ? u.inputTokenCount() : 0;
            int outTok = u != null && u.outputTokenCount() != null ? u.outputTokenCount() : 0;
            int cachedTok = extractCachedTokens(u);
            recordQuietly(userId, exerciseId, source, target, u, totalMs, "OK");
            return new ChatResult(response.aiMessage(), inTok, cachedTok, outTok, ttftMs, totalMs);
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordQuietly(userId, exerciseId, source, target, null, totalMs, "CANCELLED");
            throw new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "LLM call cancelled");
        } catch (Exception ex) {
            long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordQuietly(userId, exerciseId, source, target, null, totalMs, "ERROR");
            if (ex.getCause() instanceof BusinessException be) {
                throw be;
            }
            String msg = ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage();
            LOG.warn("LLM call failed for model {}: {}", target.modelId(), msg);
            throw new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "Model call failed: " + (msg == null ? "timeout/error" : msg));
        } finally {
            concurrencyGate.release();
        }
    }

    /** Optional synchronous 1-shot connectivity probe (never blocks exercise creation). */
    public TestConnectionResult testConnection(UUID userId, ModelTarget target) {
        long start = System.nanoTime();
        try {
            ChatResult res = streamChat(userId, null, "TEST", target,
                List.of(UserMessage.from("Reply with the single word OK.")),
                List.of(), Math.min(64, target.maxOutputTokens()), StreamCallbacks.noop());
            String text = res.aiMessage() != null && res.aiMessage().text() != null ? res.aiMessage().text().trim() : "";
            return new TestConnectionResult(true, res.totalMs(), target.modelId(),
                text.length() > 120 ? text.substring(0, 120) : text, null);
        } catch (Exception ex) {
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            return new TestConnectionResult(false, ms, target.modelId(), null, ex.getMessage());
        }
    }

    private StreamingChatModel buildClient(ModelTarget target, int maxOut) {
        SsrfGuard.ValidatedEndpoint endpoint = ssrfGuard.validateAndResolve(target.baseUrl());
        String baseUrl = endpoint.uri().toString();
        HttpClientBuilder pinned = new PinnedHttpClientBuilder(
            ssrfGuard, endpoint, connectTimeout, readTimeout, virtualExecutor);
        return switch (target.protocol()) {
            case ANTHROPIC -> buildAnthropic(target, maxOut, baseUrl, pinned);
            case OPENAI_RESPONSES -> buildOpenAiResponses(target, maxOut, baseUrl, pinned);
            case OPENAI_CHAT -> buildOpenAiChat(target, maxOut, baseUrl, pinned);
        };
    }

    private StreamingChatModel buildAnthropic(ModelTarget target, int maxOut, String baseUrl, HttpClientBuilder http) {
        var b = AnthropicStreamingChatModel.builder()
            .baseUrl(baseUrl)
            .apiKey(target.apiKey())
            .modelName(target.modelId())
            .maxTokens(maxOut)
            .temperature(target.temperature())
            .httpClientBuilder(http)
            .returnThinking(true)
            .sendThinking(target.thinkingEnabled())
            .cacheSystemMessages(true)
            .cacheTools(true)
            .cacheAutomatically(true)
            .logRequests(false)
            .logResponses(false)
            .logger(NOPLogger.NOP_LOGGER);
        if (target.thinkingEnabled()) {
            int budget = target.thinkingBudgetTokens() != null ? target.thinkingBudgetTokens() : 1024;
            if (budget < 1024 || budget >= maxOut) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid Anthropic thinking budget");
            }
            b.thinkingType("enabled").thinkingBudgetTokens(budget);
        } else {
            b.thinkingType("disabled");
        }
        return b.build();
    }

    private StreamingChatModel buildOpenAiResponses(ModelTarget target, int maxOut, String baseUrl, HttpClientBuilder http) {
        if (target.thinkingEnabled() && "DEEPSEEK".equalsIgnoreCase(target.preset())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "DeepSeek does not support thinking on OPENAI_RESPONSES");
        }
        String endpoint = URI.create(baseUrl).getRawQuery() == null ? baseUrl.replaceAll("/+$", "") : baseUrl;
        var b = OpenAiResponsesStreamingChatModel.builder()
            .baseUrl(endpoint)
            .apiKey(target.apiKey())
            .modelName(target.modelId())
            .maxOutputTokens(maxOut)
            .temperature(target.temperature())
            .httpClientBuilder(http)
            .store(false)
            .logRequests(false)
            .logResponses(false);
        if (target.thinkingEnabled()) {
            b.reasoningEffort(target.reasoningEffort() == null ? "medium" : target.reasoningEffort())
                .reasoningSummary("auto")
                .include(List.of("reasoning.encrypted_content"));
        } else {
            b.reasoningEffort("none");
        }
        return b.build();
    }

    private StreamingChatModel buildOpenAiChat(ModelTarget target, int maxOut, String baseUrl, HttpClientBuilder http) {
        var b = OpenAiStreamingChatModel.builder()
            .baseUrl(baseUrl)
            .apiKey(target.apiKey())
            .modelName(target.modelId())
            .maxTokens(maxOut)
            .temperature(target.temperature())
            .httpClientBuilder(http)
            .returnThinking(true)
            .sendThinking(target.thinkingEnabled())
            .logRequests(false)
            .logResponses(false)
            .logger(NOPLogger.NOP_LOGGER);
        if ("DEEPSEEK".equalsIgnoreCase(target.preset())) {
            b.customParameters(Map.of("thinking", Map.of("type", target.thinkingEnabled() ? "enabled" : "disabled")));
        }
        if (target.thinkingEnabled() && target.reasoningEffort() != null) {
            b.reasoningEffort(target.reasoningEffort());
        }
        return b.build();
    }

    private boolean acquirePermit() {
        try {
            return concurrencyGate.tryAcquire(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void markFirstToken(long startNanos, AtomicLong firstTokenMs) {
        if (firstTokenMs.get() < 0) {
            firstTokenMs.compareAndSet(-1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        }
    }

    private int extractCachedTokens(TokenUsage u) {
        if (u == null) {
            return 0;
        }
        try {
            var m = u.getClass().getMethod("inputTokensDetails");
            Object details = m.invoke(u);
            if (details != null) {
                var cm = details.getClass().getMethod("cachedTokens");
                Object val = cm.invoke(details);
                if (val instanceof Number n) {
                    return n.intValue();
                }
            }
        } catch (Exception ignored) {
            // optional provider detail
        }
        return 0;
    }

    private void recordQuietly(UUID userId, UUID exerciseId, String source, ModelTarget target,
                               TokenUsage u, long latencyMs, String status) {
        if (userId == null) {
            return;
        }
        try {
            int inTok = u != null && u.inputTokenCount() != null ? u.inputTokenCount() : 0;
            int outTok = u != null && u.outputTokenCount() != null ? u.outputTokenCount() : 0;
            configService.recordUsage(userId, exerciseId, source, target, inTok, extractCachedTokens(u), outTok, latencyMs, status);
        } catch (Exception ex) {
            LOG.debug("Usage log write skipped: {}", ex.getMessage());
        }
    }

    /** Builds a LangChain4j HttpClient pinned strictly to the pre-resolved IP address in ValidatedEndpoint. */
    private static final class PinnedHttpClientBuilder implements HttpClientBuilder {
        private final SsrfGuard ssrfGuard;
        private final SsrfGuard.ValidatedEndpoint endpoint;
        private final ExecutorService executor;
        private Duration connectTimeout;
        private Duration readTimeout;

        PinnedHttpClientBuilder(
            SsrfGuard ssrfGuard,
            SsrfGuard.ValidatedEndpoint endpoint,
            Duration connectTimeout,
            Duration readTimeout,
            ExecutorService executor
        ) {
            this.ssrfGuard = ssrfGuard;
            this.endpoint = endpoint;
            this.connectTimeout = connectTimeout;
            this.readTimeout = readTimeout;
            this.executor = executor;
        }

        @Override
        public Duration connectTimeout() {
            return connectTimeout;
        }

        @Override
        public HttpClientBuilder connectTimeout(Duration timeout) {
            if (timeout != null) {
                this.connectTimeout = timeout;
            }
            return this;
        }

        @Override
        public Duration readTimeout() {
            return readTimeout;
        }

        @Override
        public HttpClientBuilder readTimeout(Duration timeout) {
            if (timeout != null) {
                this.readTimeout = timeout;
            }
            return this;
        }

        @Override
        public HttpClient build() {
            return new PinnedLangChainHttpClient(ssrfGuard, endpoint, connectTimeout, readTimeout, executor);
        }
    }

    /** LangChain4j HttpClient executing synchronous and SSE requests over {@link SsrfGuard#openPinnedConnection}. */
    private static final class PinnedLangChainHttpClient implements HttpClient {
        private final SsrfGuard ssrfGuard;
        private final SsrfGuard.ValidatedEndpoint endpoint;
        private final Duration connectTimeout;
        private final Duration readTimeout;
        private final ExecutorService executor;

        PinnedLangChainHttpClient(
            SsrfGuard ssrfGuard,
            SsrfGuard.ValidatedEndpoint endpoint,
            Duration connectTimeout,
            Duration readTimeout,
            ExecutorService executor
        ) {
            this.ssrfGuard = ssrfGuard;
            this.endpoint = endpoint;
            this.connectTimeout = connectTimeout;
            this.readTimeout = readTimeout;
            this.executor = executor;
        }

        @Override
        public SuccessfulHttpResponse execute(HttpRequest request) {
            HttpURLConnection conn = null;
            try {
                conn = openAndSend(request);
                int status = conn.getResponseCode();
                Map<String, List<String>> headers = copyHeaders(conn);
                byte[] body = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (status < 200 || status >= 300) {
                    throw new HttpException(status, new String(body, StandardCharsets.UTF_8));
                }
                return SuccessfulHttpResponse.builder()
                    .statusCode(status)
                    .headers(headers)
                    .body(body)
                    .build();
            } catch (SocketTimeoutException ex) {
                if (conn != null) {
                    conn.disconnect();
                }
                throw new TimeoutException(ex);
            } catch (IOException ex) {
                if (conn != null) {
                    conn.disconnect();
                }
                throw new UncheckedIOException(ex);
            }
        }

        @Override
        public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
            executor.execute(() -> {
                HttpURLConnection conn = null;
                try {
                    conn = openAndSend(request);
                    int status = conn.getResponseCode();
                    Map<String, List<String>> headers = copyHeaders(conn);
                    if (status < 200 || status >= 300) {
                        byte[] errBytes = readStream(conn.getErrorStream());
                        conn.disconnect();
                        HttpException httpEx = new HttpException(status, new String(errBytes, StandardCharsets.UTF_8));
                        ServerSentEventListenerUtils.ignoringExceptions(() -> listener.onError(httpEx));
                        return;
                    }
                    SuccessfulHttpResponse openResp = SuccessfulHttpResponse.builder()
                        .statusCode(status)
                        .headers(headers)
                        .build();
                    ServerSentEventListenerUtils.ignoringExceptions(() -> listener.onOpen(openResp));
                    try (InputStream in = conn.getInputStream()) {
                        parser.parse(in, listener);
                    }
                    ServerSentEventListenerUtils.ignoringExceptions(listener::onClose);
                } catch (Throwable t) {
                    if (conn != null) {
                        conn.disconnect();
                    }
                    Throwable mapped = t instanceof SocketTimeoutException ? new TimeoutException(t) : t;
                    ServerSentEventListenerUtils.ignoringExceptions(() -> listener.onError(mapped));
                }
            });
        }

        private HttpURLConnection openAndSend(HttpRequest request) throws IOException {
            HttpURLConnection conn = ssrfGuard.openPinnedConnection(
                endpoint, URI.create(request.url()), connectTimeout, readTimeout);
            conn.setRequestMethod(request.method().name());
            if (request.headers() != null) {
                for (Map.Entry<String, List<String>> entry : request.headers().entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        for (String val : entry.getValue()) {
                            if (val != null) {
                                conn.addRequestProperty(entry.getKey(), val);
                            }
                        }
                    }
                }
            }
            String body = request.body();
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            } else if (request.method() == HttpMethod.POST) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(0);
            }
            return conn;
        }

        private static Map<String, List<String>> copyHeaders(HttpURLConnection conn) {
            Map<String, List<String>> copied = new LinkedHashMap<>();
            conn.getHeaderFields().forEach((name, values) -> {
                if (name != null && values != null) {
                    copied.put(name, List.copyOf(values));
                }
            });
            return copied;
        }

        private static byte[] readStream(InputStream in) throws IOException {
            if (in == null) {
                return new byte[0];
            }
            try (InputStream stream = in) {
                return stream.readAllBytes();
            }
        }
    }
}
