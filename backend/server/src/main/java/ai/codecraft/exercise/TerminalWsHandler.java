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
import java.util.concurrent.ConcurrentHashMap;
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
 * Authenticates session + Redis control token ONCE at handshake; zero DB queries per keystroke.
 */
@Component
public class TerminalWsHandler extends TextWebSocketHandler {
    private static final Logger LOG = LoggerFactory.getLogger(TerminalWsHandler.class);
    private static final CloseStatus CLOSE_CONTROL_TAKEN =
        new CloseStatus(4001, "Control taken over by another tab");
    private static final CloseStatus CLOSE_EXERCISE_ENDED =
        new CloseStatus(4002, "Exercise ended");

    private record ActiveSession(
        WebSocketSession ws,
        UUID exerciseId,
        long fenceEpoch,
        StreamObserver<TerminalClientFrame> reqStream
    ) {}

    private final AuthService authService;
    private final ExerciseService exerciseService;
    private final SandboxGateway sandbox;
    private final SseHub sseHub;
    private final ObjectMapper mapper;
    private final ConcurrentHashMap<String, ActiveSession> activeSessions = new ConcurrentHashMap<>();

    public TerminalWsHandler(
        AuthService authService,
        ExerciseService exerciseService,
        SandboxGateway sandbox,
        SseHub sseHub,
        ControlBus controlBus,
        ObjectMapper mapper
    ) {
        this.authService = authService;
        this.exerciseService = exerciseService;
        this.sandbox = sandbox;
        this.sseHub = sseHub;
        this.mapper = mapper;
        controlBus.addListener(this::onControlCommand);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) throws Exception {
        try {
            UserSession user = authenticate(ws);
            UUID exerciseId = extractExerciseId(ws.getUri());
            String controlToken = queryParam(ws.getUri(), "controlToken");
            int cols = parseInt(queryParam(ws.getUri(), "cols"), 100);
            int rows = parseInt(queryParam(ws.getUri(), "rows"), 28);

            ExerciseView ex = exerciseService.requireOwned(user.userId(), exerciseId);
            if (!"ACTIVE".equals(ex.state())) {
                ws.close(CloseStatus.POLICY_VIOLATION.withReason("Exercise not ACTIVE"));
                return;
            }
            long fence = exerciseService.verifyControl(user.userId(), exerciseId, controlToken);
            String proxyToken = exerciseService.issueProxyTokenIfAvailable(ex);

            StreamObserver<TerminalClientFrame> reqStream = sandbox.attachTerminal(
                ex.sandboxNodeId(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(TerminalServerFrame frame) {
                        if (!ws.isOpen()) {
                            return;
                        }
                        try {
                            switch (frame.getFrameCase()) {
                                case OUTPUT -> sendJson(ws, Map.of("type", "output",
                                    "data", frame.getOutput().toString(StandardCharsets.UTF_8)));
                                case REVISION -> {
                                    long rev = frame.getRevision();
                                    if (rev > ex.revision()) {
                                        exerciseService.updateRevision(exerciseId, rev);
                                        var tree = exerciseService.listFiles(user.userId(), exerciseId);
                                        sseHub.broadcast(exerciseId, "workspace_updated", Map.of(
                                            "revision", tree.revision(), "paths", tree.paths(), "hashes", tree.hashes()));
                                    }
                                }
                                case ERROR -> sendJson(ws, Map.of("type", "error", "message", frame.getError()));
                                case EXIT_CODE -> sendJson(ws, Map.of("type", "exit", "code", frame.getExitCode()));
                                case OPENED -> sendJson(ws, Map.of("type", "opened"));
                                default -> { }
                            }
                        } catch (Exception ignored) {
                            // WebSocket closed
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        closeQuietly(ws, CloseStatus.SERVER_ERROR);
                    }

                    @Override
                    public void onCompleted() {
                        closeQuietly(ws, CloseStatus.NORMAL);
                    }
                });

            activeSessions.put(ws.getId(), new ActiveSession(ws, exerciseId, fence, reqStream));
            reqStream.onNext(TerminalClientFrame.newBuilder()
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
            LOG.debug("Terminal handshake rejected: {}", ex.getMessage());
            closeQuietly(ws, CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
        ActiveSession session = activeSessions.get(ws.getId());
        if (session == null) {
            return;
        }
        StreamObserver<TerminalClientFrame> reqStream = session.reqStream();
        try {
            JsonNode node = mapper.readTree(message.getPayload());
            String type = node.path("type").asText("");
            switch (type) {
                case "input" -> {
                    String data = node.path("data").asText("");
                    if (!data.isEmpty()) {
                        reqStream.onNext(TerminalClientFrame.newBuilder()
                            .setStdin(ByteString.copyFromUtf8(data))
                            .build());
                    }
                }
                case "resize" -> {
                    int cols = Math.max(20, Math.min(400, node.path("cols").asInt(100)));
                    int rows = Math.max(5, Math.min(120, node.path("rows").asInt(28)));
                    reqStream.onNext(TerminalClientFrame.newBuilder()
                        .setResize(TerminalSize.newBuilder().setCols(cols).setRows(rows).build())
                        .build());
                }
                case "sync" -> reqStream.onNext(TerminalClientFrame.newBuilder().setSync(true).build());
                default -> { }
            }
        } catch (Exception ex) {
            LOG.debug("Terminal message ignored: {}", ex.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        ActiveSession session = activeSessions.remove(ws.getId());
        if (session != null) {
            completeStreamQuietly(session.reqStream());
        }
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
            completeStreamQuietly(session.reqStream());
        }
    }

    private static void completeStreamQuietly(StreamObserver<TerminalClientFrame> reqStream) {
        try {
            reqStream.onCompleted();
        } catch (Exception ignored) {
            // ignore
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

    private static String queryParam(URI uri, String key) {
        if (uri == null || uri.getRawQuery() == null) {
            return null;
        }
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static int parseInt(String val, int def) {
        try {
            return val == null ? def : Integer.parseInt(val);
        } catch (Exception ex) {
            return def;
        }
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
