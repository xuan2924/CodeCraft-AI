package ai.codecraft.exercise;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.v1.TerminalClientFrame;
import ai.codecraft.sandbox.v1.TerminalOpen;
import ai.codecraft.sandbox.v1.TerminalServerFrame;
import ai.codecraft.sandbox.v1.TerminalSize;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * Native low-latency WebSocket <-> gRPC PTY bridge.
 * The session cookie authenticates the handshake; the control token is sent in the first
 * WebSocket auth frame (never in the URL query) and verified once. Zero DB queries per keystroke.
 */
@Component
public class TerminalWsHandler extends TextWebSocketHandler {
    private static final Logger LOG = LoggerFactory.getLogger(TerminalWsHandler.class);
    private static final CloseStatus CLOSE_CONTROL_TAKEN =
        new CloseStatus(4001, "Control taken over by another tab");
    private static final CloseStatus CLOSE_EXERCISE_ENDED =
        new CloseStatus(4002, "Exercise ended");
    private static final CloseStatus CLOSE_BACKPRESSURE =
        new CloseStatus(4003, "Terminal request queue overflow");
    private static final int MAX_PENDING_CLIENT_FRAMES = 256;
    private static final int MAX_INPUT_CHARS = 64 * 1024;

    private record PendingSession(WebSocketSession ws, UserSession user, UUID exerciseId) {}

    private static final class ActiveSession {
        private final WebSocketSession ws;
        private final UUID exerciseId;
        private final long fenceEpoch;
        private final BoundedReqStream reqStream;

        private ActiveSession(WebSocketSession ws, UUID exerciseId, long fenceEpoch, BoundedReqStream reqStream) {
            this.ws = ws;
            this.exerciseId = exerciseId;
            this.fenceEpoch = fenceEpoch;
            this.reqStream = reqStream;
        }

        private WebSocketSession ws() {
            return ws;
        }

        private UUID exerciseId() {
            return exerciseId;
        }

        private long fenceEpoch() {
            return fenceEpoch;
        }

        private BoundedReqStream reqStream() {
            return reqStream;
        }
    }

    /**
     * Serializes StreamObserver sends on a dedicated virtual thread and bounds pending frames so a
     * slow gRPC transport can never grow an unbounded queue on the WebSocket callback thread.
     */
    private static final class BoundedReqStream {
        private static final TerminalClientFrame CLOSE_FRAME = TerminalClientFrame.getDefaultInstance();
        private final StreamObserver<TerminalClientFrame> delegate;
        private final ArrayBlockingQueue<TerminalClientFrame> queue =
            new ArrayBlockingQueue<>(MAX_PENDING_CLIENT_FRAMES);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Thread sender;

        private BoundedReqStream(String name, StreamObserver<TerminalClientFrame> delegate) {
            this.delegate = delegate;
            this.sender = Thread.ofVirtual().name(name).start(this::run);
        }

        private boolean offer(TerminalClientFrame frame) {
            if (closed.get()) {
                return false;
            }
            return queue.offer(frame);
        }

        private void close() {
            if (closed.compareAndSet(false, true)) {
                if (!queue.offer(CLOSE_FRAME)) {
                    // Queue is full: drop one pending frame so completion is always delivered.
                    queue.poll();
                    queue.offer(CLOSE_FRAME);
                }
            }
        }

        private void run() {
            try {
                while (true) {
                    TerminalClientFrame frame = queue.take();
                    if (frame == CLOSE_FRAME) {
                        return;
                    }
                    delegate.onNext(frame);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException ex) {
                LOG.debug("Terminal request stream closed: {}", ex.getMessage());
            } finally {
                try {
                    delegate.onCompleted();
                } catch (RuntimeException ignored) {
                    // transport already closed
                }
            }
        }
    }

    private final AuthService authService;
    private final ExerciseService exerciseService;
    private final SandboxGateway sandbox;
    private final SseHub sseHub;
    private final ObjectMapper mapper;
    private final ExecutorService terminalExecutor;
    private final ConcurrentHashMap<String, PendingSession> pendingSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveSession> activeSessions = new ConcurrentHashMap<>();

    public TerminalWsHandler(
        AuthService authService,
        ExerciseService exerciseService,
        SandboxGateway sandbox,
        SseHub sseHub,
        ControlBus controlBus,
        ObjectMapper mapper,
        ExecutorService terminalExecutor
    ) {
        this.authService = authService;
        this.exerciseService = exerciseService;
        this.sandbox = sandbox;
        this.sseHub = sseHub;
        this.mapper = mapper;
        this.terminalExecutor = terminalExecutor;
        controlBus.addListener(this::onControlCommand);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) {
        try {
            UserSession user = authenticate(ws);
            UUID exerciseId = extractExerciseId(ws.getUri());
            pendingSessions.put(ws.getId(), new PendingSession(ws, user, exerciseId));
        } catch (Exception ex) {
            LOG.debug("Terminal handshake rejected: {}", ex.getMessage());
            closeQuietly(ws, CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override
    public void handleTextMessage(WebSocketSession ws, TextMessage message) {
        try {
            JsonNode node = mapper.readTree(message.getPayload());
            ActiveSession session = activeSessions.get(ws.getId());
            if (session == null) {
                handleAuthFrame(ws, node);
                return;
            }
            String type = node.path("type").asText("");
            switch (type) {
                case "input" -> {
                    String data = node.path("data").asText("");
                    if (!data.isEmpty()) {
                        int limit = Math.min(data.length(), MAX_INPUT_CHARS);
                        offerOrClose(ws, session, TerminalClientFrame.newBuilder()
                            .setStdin(ByteString.copyFromUtf8(data.substring(0, limit)))
                            .build());
                    }
                }
                case "resize" -> {
                    int cols = Math.max(20, Math.min(400, node.path("cols").asInt(100)));
                    int rows = Math.max(5, Math.min(120, node.path("rows").asInt(28)));
                    offerOrClose(ws, session, TerminalClientFrame.newBuilder()
                        .setResize(TerminalSize.newBuilder().setCols(cols).setRows(rows).build())
                        .build());
                }
                case "sync" -> offerOrClose(ws, session,
                    TerminalClientFrame.newBuilder().setSync(true).build());
                default -> { }
            }
        } catch (Exception ex) {
            LOG.debug("Terminal message ignored: {}", ex.getMessage());
        }
    }

    private void handleAuthFrame(WebSocketSession ws, JsonNode node) {
        PendingSession pending = pendingSessions.get(ws.getId());
        if (pending == null) {
            return;
        }
        if (!"auth".equals(node.path("type").asText(""))) {
            pendingSessions.remove(ws.getId());
            closeQuietly(ws, CloseStatus.POLICY_VIOLATION.withReason("First frame must be auth"));
            return;
        }
        String controlToken = node.path("controlToken").asText("");
        if (controlToken.isBlank()) {
            pendingSessions.remove(ws.getId());
            closeQuietly(ws, CloseStatus.POLICY_VIOLATION.withReason("Missing control token"));
            return;
        }
        int cols = Math.max(20, Math.min(400, node.path("cols").asInt(100)));
        int rows = Math.max(5, Math.min(120, node.path("rows").asInt(28)));

        if (!pendingSessions.remove(ws.getId(), pending)) {
            return; // a concurrent first frame already consumed the pending handshake
        }
        UUID exerciseId = pending.exerciseId();
        UserSession user = pending.user();
        try {
            ExerciseView ex = exerciseService.requireOwned(user.userId(), exerciseId);
            if (!"ACTIVE".equals(ex.state())) {
                pendingSessions.remove(ws.getId());
                closeQuietly(ws, CloseStatus.POLICY_VIOLATION.withReason("Exercise not ACTIVE"));
                return;
            }
            long fence = exerciseService.verifyControl(user.userId(), exerciseId, controlToken);
            String proxyToken = exerciseService.issueProxyTokenIfAvailable(ex);

            AtomicLong revisionBaseline = new AtomicLong(ex.revision());
            AtomicReference<CompletableFuture<Void>> revisionTail =
                new AtomicReference<>(CompletableFuture.completedFuture(null));
            AtomicReference<BoundedReqStream> writerRef = new AtomicReference<>();
            StreamObserver<TerminalServerFrame> responseObserver = new StreamObserver<>() {
                @Override
                public void onNext(TerminalServerFrame frame) {
                    if (!ws.isOpen()) {
                        return;
                    }
                    try {
                        switch (frame.getFrameCase()) {
                            case OUTPUT -> sendJson(ws, Map.of("type", "output",
                                "data", frame.getOutput().toString(StandardCharsets.UTF_8)));
                            case REVISION -> scheduleRevisionRefresh(
                                ws, exerciseId, user.userId(), frame.getRevision(), revisionBaseline, revisionTail);
                            case ERROR -> sendJson(ws, Map.of("type", "error", "message", frame.getError()));
                            case EXIT_CODE -> sendJson(ws, Map.of("type", "exit", "code", frame.getExitCode()));
                            case OPENED -> sendJson(ws, Map.of("type", "opened"));
                            default -> { }
                        }
                    } catch (Exception ex) {
                        LOG.debug("Terminal frame dropped: {}", ex.getMessage());
                    }
                }

                @Override
                public void onError(Throwable t) {
                    completeWriter(writerRef);
                    closeQuietly(ws, CloseStatus.SERVER_ERROR);
                }

                @Override
                public void onCompleted() {
                    completeWriter(writerRef);
                    closeQuietly(ws, CloseStatus.NORMAL);
                }
            };

            StreamObserver<TerminalClientFrame> reqStream = sandbox.attachTerminal(
                ex.sandboxNodeId(), responseObserver);
            BoundedReqStream writer = new BoundedReqStream("terminal-req-" + ws.getId(), reqStream);
            writerRef.set(writer);
            ActiveSession session = new ActiveSession(ws, exerciseId, fence, writer);
            pendingSessions.remove(ws.getId(), pending);
            activeSessions.put(ws.getId(), session);
            writer.offer(TerminalClientFrame.newBuilder()
                .setOpen(TerminalOpen.newBuilder()
                    .setExerciseId(exerciseId.toString())
                    .setProblemId(ex.problemId())
                    .setFenceEpoch(fence)
                    .setCols(cols)
                    .setRows(rows)
                    .setLlmProxyToken(proxyToken)
                    .build())
                .build());
        } catch (Exception ex) {
            LOG.debug("Terminal auth frame rejected: {}", ex.getMessage());
            pendingSessions.remove(ws.getId(), pending);
            closeQuietly(ws, CloseStatus.POLICY_VIOLATION.withReason("Invalid control token"));
        }
    }

    private void scheduleRevisionRefresh(
        WebSocketSession ws,
        UUID exerciseId,
        UUID userId,
        long revision,
        AtomicLong baseline,
        AtomicReference<CompletableFuture<Void>> tail
    ) {
        if (revision <= baseline.get()) {
            return;
        }
        // Serialize refreshes per session so a slow listFiles() cannot be overtaken by a newer revision.
        tail.updateAndGet(previous -> previous.handle((ignored, error) -> null).thenRunAsync(() -> {
            if (!ws.isOpen() || revision <= baseline.get()) {
                return;
            }
            try {
                exerciseService.updateRevision(exerciseId, revision);
                var tree = exerciseService.listFiles(userId, exerciseId);
                sseHub.broadcast(exerciseId, "workspace_updated", Map.of(
                    "revision", tree.revision(), "paths", tree.paths(), "hashes", tree.hashes()));
                baseline.accumulateAndGet(tree.revision(), Math::max);
            } catch (Exception ex) {
                LOG.debug("Terminal revision refresh failed: {}", ex.getMessage());
            }
        }, terminalExecutor));
    }

    private static void completeWriter(AtomicReference<BoundedReqStream> writerRef) {
        BoundedReqStream writer = writerRef.get();
        if (writer != null) {
            writer.close();
        }
    }

    private void offerOrClose(WebSocketSession ws, ActiveSession session, TerminalClientFrame frame) {
        if (!session.reqStream().offer(frame)) {
            activeSessions.remove(ws.getId(), session);
            session.reqStream().close();
            closeQuietly(ws, CLOSE_BACKPRESSURE);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        pendingSessions.remove(ws.getId());
        ActiveSession session = activeSessions.remove(ws.getId());
        if (session != null) {
            session.reqStream().close();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession ws, Throwable exception) {
        LOG.debug("Terminal transport error: {}", exception.getMessage());
        pendingSessions.remove(ws.getId());
        ActiveSession session = activeSessions.remove(ws.getId());
        if (session != null) {
            session.reqStream().close();
        }
        closeQuietly(ws, CloseStatus.SERVER_ERROR);
    }

    private void onControlCommand(UUID exerciseId, JsonNode node) {
        if (exerciseId == null || node == null) {
            return;
        }
        String action = node.path("action").asText("");
        if ("CONTROL_TAKEN".equals(action)) {
            long generation = node.path("generation").asLong(0L);
            kickMatching(
                exerciseId,
                s -> generation <= 0 || s.fenceEpoch() < generation,
                "CONTROL_TAKEN",
                "控制权已被其他标签页接管，终端连接已断开；请先接管控制权后点击重连终端。",
                CLOSE_CONTROL_TAKEN
            );
        } else if ("EXERCISE_ENDED".equals(action)) {
            kickMatching(
                exerciseId,
                s -> true,
                "EXERCISE_ENDED",
                "演练已结束，终端连接已断开。",
                CLOSE_EXERCISE_ENDED
            );
        }
    }

    private void kickMatching(
        UUID exerciseId,
        Predicate<ActiveSession> predicate,
        String reason,
        String message,
        CloseStatus closeStatus
    ) {
        for (ActiveSession session : List.copyOf(activeSessions.values())) {
            if (!exerciseId.equals(session.exerciseId()) || !predicate.test(session)) {
                continue;
            }
            if (!activeSessions.remove(session.ws().getId(), session)) {
                continue;
            }
            try {
                sendJson(session.ws(), Map.of("type", "kicked", "reason", reason, "message", message));
            } catch (Exception ignored) {
                // ignore send failure on closing socket
            }
            closeQuietly(session.ws(), closeStatus);
            session.reqStream().close();
        }
    }

    private UserSession authenticate(WebSocketSession ws) {
        Object preAuthenticated = ws.getAttributes().get(AuthInterceptor.SESSION_ATTR);
        if (preAuthenticated instanceof UserSession session) {
            return session;
        }
        List<String> cookieHeaders = ws.getHandshakeHeaders().get("Cookie");
        if (cookieHeaders != null) {
            for (String header : cookieHeaders) {
                for (String part : header.split(";")) {
                    String trimmed = part.trim();
                    if (trimmed.startsWith(AuthInterceptor.SESSION_COOKIE + "=")) {
                        String raw = trimmed.substring((AuthInterceptor.SESSION_COOKIE + "=").length());
                        var session = authService.authenticate(raw);
                        if (session.isPresent()) {
                            return session.get();
                        }
                    }
                }
            }
        }
        throw new IllegalStateException("Unauthorized terminal connection");
    }

    private static UUID extractExerciseId(URI uri) {
        if (uri == null || uri.getPath() == null) {
            throw new IllegalArgumentException("Missing URI");
        }
        // /api/exercises/{id}/terminal
        String[] parts = uri.getPath().split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("exercises".equals(parts[i])) {
                return UUID.fromString(parts[i + 1]);
            }
        }
        throw new IllegalArgumentException("Missing exerciseId in path");
    }

    private void sendJson(WebSocketSession ws, Map<String, Object> payload) throws IOException {
        synchronized (ws) {
            if (ws.isOpen()) {
                ws.sendMessage(new TextMessage(mapper.writeValueAsString(payload)));
            }
        }
    }

    private static void closeQuietly(WebSocketSession ws, CloseStatus status) {
        try {
            if (ws.isOpen()) {
                ws.close(status);
            }
        } catch (Exception ignored) {
            // ignore
        }
    }
}
