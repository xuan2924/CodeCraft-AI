package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.AppProperties;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.exercise.TerminalWsHandler;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ProxyTokenService;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.RedisStateService.ControlLease;
import ai.codecraft.redis.SseHub;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.v1.TerminalClientFrame;
import ai.codecraft.sandbox.v1.TerminalServerFrame;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

class TerminalControlKickTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ExecutorService terminalExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void shutdownExecutor() {
        terminalExecutor.shutdownNow();
    }

    @Test
    @SuppressWarnings("unchecked")
    void controlBusTakeoverAndExerciseEndKickOnlyMatchingTerminalSessions() throws Exception {
        AuthService authService = mock(AuthService.class);
        ExerciseService exerciseService = mock(ExerciseService.class);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        SseHub sseHub = mock(SseHub.class);
        RedisStateService redis = mock(RedisStateService.class);
        ControlBus controlBus = new ControlBus(redis, MAPPER);

        TerminalWsHandler handler = new TerminalWsHandler(
            authService, exerciseService, sandbox, sseHub, controlBus, MAPPER, terminalExecutor);

        UUID userId = UUID.randomUUID();
        UUID ex1 = UUID.randomUUID();
        UUID ex2 = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "sess-hash");

        when(exerciseService.requireOwned(userId, ex1)).thenReturn(activeExercise(ex1, userId));
        when(exerciseService.requireOwned(userId, ex2)).thenReturn(activeExercise(ex2, userId));
        when(exerciseService.issueProxyTokenIfAvailable(any())).thenReturn("");
        when(exerciseService.verifyControl(userId, ex1, "tok-1")).thenReturn(1L);
        when(exerciseService.verifyControl(userId, ex1, "tok-2")).thenReturn(2L);
        when(exerciseService.verifyControl(userId, ex2, "tok-other")).thenReturn(1L);

        StreamObserver<TerminalClientFrame> stream1 = mock(StreamObserver.class);
        StreamObserver<TerminalClientFrame> stream2 = mock(StreamObserver.class);
        StreamObserver<TerminalClientFrame> streamOther = mock(StreamObserver.class);
        when(sandbox.attachTerminal(eq("default"), any()))
            .thenReturn(stream1, stream2, streamOther);

        List<String> sent1 = new CopyOnWriteArrayList<>();
        List<String> sent2 = new CopyOnWriteArrayList<>();
        List<String> sentOther = new CopyOnWriteArrayList<>();
        AtomicBoolean open1 = new AtomicBoolean(true);
        AtomicBoolean open2 = new AtomicBoolean(true);
        AtomicBoolean openOther = new AtomicBoolean(true);

        WebSocketSession ws1 = mockWs("ws-1", user, ex1, open1, sent1);
        WebSocketSession ws2 = mockWs("ws-2", user, ex1, open2, sent2);
        WebSocketSession wsOther = mockWs("ws-other", user, ex2, openOther, sentOther);

        handler.afterConnectionEstablished(ws1);
        handler.afterConnectionEstablished(ws2);
        handler.afterConnectionEstablished(wsOther);
        handler.handleTextMessage(ws1, authFrame("tok-1"));
        handler.handleTextMessage(ws2, authFrame("tok-2"));
        handler.handleTextMessage(wsOther, authFrame("tok-other"));

        // 1. Tab 2 takes over ex1 -> generation 2 kicks ws1 (fence=1 < 2), keeps ws2 (fence=2) and wsOther
        controlBus.deliverLocal(ex1, "{\"action\":\"CONTROL_TAKEN\",\"generation\":2}");

        assertThat(open1.get()).isFalse();
        assertThat(open2.get()).isTrue();
        assertThat(openOther.get()).isTrue();

        ArgumentCaptor<CloseStatus> status1 = ArgumentCaptor.forClass(CloseStatus.class);
        verify(ws1).close(status1.capture());
        assertThat(status1.getValue().getCode()).isEqualTo(4001);
        assertThat(status1.getValue().getReason()).contains("Control");
        verify(stream1, timeout(2000)).onCompleted();
        verify(ws2, never()).close(any());
        verify(stream2, after(100).never()).onCompleted();
        verify(wsOther, never()).close(any());

        assertThat(sent1).hasSize(1);
        JsonNode kickMsg1 = MAPPER.readTree(sent1.get(0));
        assertThat(kickMsg1.path("type").asText()).isEqualTo("kicked");
        assertThat(kickMsg1.path("reason").asText()).isEqualTo("CONTROL_TAKEN");
        assertThat(kickMsg1.path("message").asText()).isNotBlank();

        // 2. Exercise ex1 ends -> kicks ws2, keeps wsOther
        controlBus.deliverLocal(ex1, "{\"action\":\"EXERCISE_ENDED\"}");

        assertThat(open2.get()).isFalse();
        assertThat(openOther.get()).isTrue();

        ArgumentCaptor<CloseStatus> status2 = ArgumentCaptor.forClass(CloseStatus.class);
        verify(ws2).close(status2.capture());
        assertThat(status2.getValue().getCode()).isEqualTo(4002);
        verify(stream2, timeout(2000)).onCompleted();
        verify(wsOther, never()).close(any());

        assertThat(sent2).hasSize(1);
        JsonNode kickMsg2 = MAPPER.readTree(sent2.get(0));
        assertThat(kickMsg2.path("type").asText()).isEqualTo("kicked");
        assertThat(kickMsg2.path("reason").asText()).isEqualTo("EXERCISE_ENDED");
        assertThat(kickMsg2.path("message").asText()).isNotBlank();
    }

    @Test
    @SuppressWarnings("unchecked")
    void controlTokenIsOnlyAcceptedFromFirstAuthFrameNotUrlQuery() throws Exception {
        AuthService authService = mock(AuthService.class);
        ExerciseService exerciseService = mock(ExerciseService.class);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        SseHub sseHub = mock(SseHub.class);
        ControlBus controlBus = mock(ControlBus.class);
        TerminalWsHandler handler = new TerminalWsHandler(
            authService, exerciseService, sandbox, sseHub, controlBus, MAPPER, terminalExecutor);

        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "sess-hash");

        AtomicBoolean open = new AtomicBoolean(true);
        List<String> sent = new CopyOnWriteArrayList<>();
        // A legacy token in the query string must not be used for authentication.
        WebSocketSession ws = mockWsWithUri("ws-query", user,
            "ws://localhost/api/exercises/" + exerciseId + "/terminal?controlToken=tok-1", open, sent);

        handler.afterConnectionEstablished(ws);
        handler.handleTextMessage(ws, new TextMessage("{\"type\":\"input\",\"data\":\"ls\\n\"}"));

        verify(sandbox, never()).attachTerminal(anyString(), any());
        ArgumentCaptor<CloseStatus> status = ArgumentCaptor.forClass(CloseStatus.class);
        verify(ws).close(status.capture());
        assertThat(status.getValue().getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
        assertThat(open.get()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void authFrameVerifiesControlTokenAndDeliversOpenAndStdinFrames() throws Exception {
        AuthService authService = mock(AuthService.class);
        ExerciseService exerciseService = mock(ExerciseService.class);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        SseHub sseHub = mock(SseHub.class);
        ControlBus controlBus = mock(ControlBus.class);
        TerminalWsHandler handler = new TerminalWsHandler(
            authService, exerciseService, sandbox, sseHub, controlBus, MAPPER, terminalExecutor);

        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "sess-hash");
        when(exerciseService.requireOwned(userId, exerciseId)).thenReturn(activeExercise(exerciseId, userId));
        when(exerciseService.verifyControl(userId, exerciseId, "tok-1")).thenReturn(5L);
        when(exerciseService.issueProxyTokenIfAvailable(any())).thenReturn("proxy-tok");

        StreamObserver<TerminalClientFrame> reqStream = mock(StreamObserver.class);
        when(sandbox.attachTerminal(eq("default"), any())).thenReturn(reqStream);

        AtomicBoolean open = new AtomicBoolean(true);
        WebSocketSession ws = mockWs("ws-auth", user, exerciseId, open, new CopyOnWriteArrayList<>());

        handler.afterConnectionEstablished(ws);
        verify(sandbox, never()).attachTerminal(anyString(), any());

        handler.handleTextMessage(ws, authFrame("tok-1"));

        verify(sandbox).attachTerminal(eq("default"), any());
        verify(reqStream, timeout(2000)).onNext(argThat(frame ->
            frame.hasOpen()
                && frame.getOpen().getFenceEpoch() == 5L
                && "cart-total".equals(frame.getOpen().getProblemId())
                && "proxy-tok".equals(frame.getOpen().getLlmProxyToken())
                && frame.getOpen().getCols() == 100
                && frame.getOpen().getRows() == 28));

        handler.handleTextMessage(ws, new TextMessage("{\"type\":\"input\",\"data\":\"pwd\\n\"}"));
        verify(reqStream, timeout(2000)).onNext(argThat(frame ->
            frame.hasStdin() && "pwd\n".equals(frame.getStdin().toStringUtf8())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void revisionRefreshRunsOffCallbackThreadAndUpdatesBaseline() throws Exception {
        AuthService authService = mock(AuthService.class);
        ExerciseService exerciseService = mock(ExerciseService.class);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        SseHub sseHub = mock(SseHub.class);
        ControlBus controlBus = mock(ControlBus.class);
        TerminalWsHandler handler = new TerminalWsHandler(
            authService, exerciseService, sandbox, sseHub, controlBus, MAPPER, terminalExecutor);

        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "sess-hash");
        when(exerciseService.requireOwned(userId, exerciseId)).thenReturn(activeExercise(exerciseId, userId));
        when(exerciseService.verifyControl(userId, exerciseId, "tok-1")).thenReturn(1L);
        when(exerciseService.issueProxyTokenIfAvailable(any())).thenReturn("");

        CountDownLatch listFilesStarted = new CountDownLatch(1);
        CountDownLatch releaseListFiles = new CountDownLatch(1);
        when(exerciseService.listFiles(userId, exerciseId)).thenAnswer(invocation -> {
            listFilesStarted.countDown();
            releaseListFiles.await(5, TimeUnit.SECONDS);
            return new FileTreeView(7, List.of("A.java"), Map.of("A.java", "hash"), List.of("src"));
        });

        StreamObserver<TerminalClientFrame> reqStream = mock(StreamObserver.class);
        when(sandbox.attachTerminal(eq("default"), any())).thenReturn(reqStream);

        AtomicBoolean open = new AtomicBoolean(true);
        WebSocketSession ws = mockWs("ws-rev", user, exerciseId, open, new CopyOnWriteArrayList<>());
        handler.afterConnectionEstablished(ws);
        handler.handleTextMessage(ws, authFrame("tok-1"));

        ArgumentCaptor<StreamObserver<TerminalServerFrame>> observerCaptor =
            ArgumentCaptor.forClass(StreamObserver.class);
        verify(sandbox).attachTerminal(eq("default"), observerCaptor.capture());
        StreamObserver<TerminalServerFrame> responseObserver = observerCaptor.getValue();

        long start = System.nanoTime();
        responseObserver.onNext(TerminalServerFrame.newBuilder().setRevision(7).build());
        long callbackMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(listFilesStarted.await(2, TimeUnit.SECONDS))
            .as("revision refresh should run on the terminal executor")
            .isTrue();
        assertThat(callbackMillis)
            .as("onNext must not block the gRPC callback thread on JDBC/gRPC work")
            .isLessThan(1000);

        releaseListFiles.countDown();
        verify(exerciseService, timeout(2000)).updateRevision(exerciseId, 7);
        verify(sseHub, timeout(2000)).broadcast(eq(exerciseId), eq("workspace_updated"), any());

        // Baseline advanced to the refreshed revision, so a duplicate notification is a no-op.
        responseObserver.onNext(TerminalServerFrame.newBuilder().setRevision(7).build());
        verify(exerciseService, after(200).times(1)).updateRevision(exerciseId, 7);
    }

    @Test
    @SuppressWarnings("unchecked")
    void transportErrorClosesRequestStreamAndSocket() throws Exception {
        AuthService authService = mock(AuthService.class);
        ExerciseService exerciseService = mock(ExerciseService.class);
        SandboxGateway sandbox = mock(SandboxGateway.class);
        SseHub sseHub = mock(SseHub.class);
        ControlBus controlBus = mock(ControlBus.class);
        TerminalWsHandler handler = new TerminalWsHandler(
            authService, exerciseService, sandbox, sseHub, controlBus, MAPPER, terminalExecutor);

        UUID userId = UUID.randomUUID();
        UUID exerciseId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "sess-hash");
        when(exerciseService.requireOwned(userId, exerciseId)).thenReturn(activeExercise(exerciseId, userId));
        when(exerciseService.verifyControl(userId, exerciseId, "tok-1")).thenReturn(1L);
        when(exerciseService.issueProxyTokenIfAvailable(any())).thenReturn("");

        StreamObserver<TerminalClientFrame> reqStream = mock(StreamObserver.class);
        when(sandbox.attachTerminal(eq("default"), any())).thenReturn(reqStream);

        AtomicBoolean open = new AtomicBoolean(true);
        WebSocketSession ws = mockWs("ws-transport", user, exerciseId, open, new CopyOnWriteArrayList<>());
        handler.afterConnectionEstablished(ws);
        handler.handleTextMessage(ws, authFrame("tok-1"));

        handler.handleTransportError(ws, new IOException("broken pipe"));

        verify(reqStream, timeout(2000)).onCompleted();
        verify(ws).close(argThat(status -> status.getCode() == CloseStatus.SERVER_ERROR.getCode()));
        assertThat(open.get()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void exerciseServiceBroadcastsControlBusKickOnTakeoverAndEnd() {
        UUID userId = UUID.randomUUID();
        UUID exId = UUID.randomUUID();
        UserSession user = new UserSession(userId, "alice", "USER", "sess-hash");

        JdbcClient jdbc = mock(JdbcClient.class);
        StatementSpec stmt = mock(StatementSpec.class);
        MappedQuerySpec<ExerciseView> querySpec = mock(MappedQuerySpec.class);
        when(jdbc.sql(anyString())).thenReturn(stmt);
        when(stmt.param(any())).thenReturn(stmt);
        when(stmt.params(any(), any())).thenReturn(stmt);
        when(stmt.update()).thenReturn(1);
        when(stmt.query(any(RowMapper.class))).thenReturn(querySpec);

        ExerciseView active = activeExercise(exId, userId);
        ExerciseView ended = new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ENDED", "BASE", 1,
            2700, Instant.now(), Instant.now(), null, "AUTO", Instant.now(), Instant.now());
        when(querySpec.optional()).thenReturn(Optional.of(active), Optional.of(active), Optional.of(ended));

        RedisStateService redis = mock(RedisStateService.class);
        when(redis.takeoverControl(exId, userId)).thenReturn(new ControlLease("ACQUIRED", "tok-new", 3L));
        when(redis.verifyControl(exId, userId, "tok-new")).thenReturn(3L);

        SseHub sseHub = mock(SseHub.class);
        ControlBus controlBus = mock(ControlBus.class);

        ExerciseService svc = new ExerciseService(
            jdbc,
            mock(ProblemCatalog.class),
            mock(SandboxGateway.class),
            redis,
            sseHub,
            controlBus,
            mock(ModelConfigService.class),
            mock(ProxyTokenService.class),
            terminalExecutor,
            MAPPER,
            mock(AppProperties.class)
        );

        var lease = svc.takeoverControl(user, exId);
        assertThat(lease.generation()).isEqualTo(3L);
        verify(sseHub).broadcast(eq(exId), eq("control_changed"), argThat(m ->
            m instanceof Map<?, ?> map && Long.valueOf(3L).equals(map.get("generation"))));
        verify(controlBus).send(eq(exId), eq("CONTROL_TAKEN"), argThat(m ->
            Long.valueOf(3L).equals(m.get("generation"))));

        ExerciseView out = svc.end(user, exId, "tok-new");
        assertThat(out.state()).isEqualTo("ENDED");
        verify(controlBus).send(eq(exId), eq("EXERCISE_ENDED"), any());
    }

    private static ExerciseView activeExercise(UUID exId, UUID userId) {
        return new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now());
    }

    private static TextMessage authFrame(String controlToken) throws Exception {
        return new TextMessage(MAPPER.writeValueAsString(Map.of(
            "type", "auth", "controlToken", controlToken, "cols", 100, "rows", 28)));
    }

    private static WebSocketSession mockWs(
        String id,
        UserSession user,
        UUID exId,
        AtomicBoolean openFlag,
        List<String> sentMessages
    ) throws Exception {
        return mockWsWithUri(id, user,
            "ws://localhost/api/exercises/" + exId + "/terminal", openFlag, sentMessages);
    }

    private static WebSocketSession mockWsWithUri(
        String id,
        UserSession user,
        String uri,
        AtomicBoolean openFlag,
        List<String> sentMessages
    ) throws Exception {
        WebSocketSession ws = mock(WebSocketSession.class);
        when(ws.getId()).thenReturn(id);
        when(ws.getAttributes()).thenReturn(Map.of(AuthInterceptor.SESSION_ATTR, user));
        when(ws.getUri()).thenReturn(URI.create(uri));
        when(ws.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(ws.isOpen()).thenAnswer(inv -> openFlag.get());
        doAnswer(inv -> {
            TextMessage msg = inv.getArgument(0);
            sentMessages.add(msg.getPayload());
            return null;
        }).when(ws).sendMessage(any(TextMessage.class));
        doAnswer(inv -> {
            openFlag.set(false);
            return null;
        }).when(ws).close(any(CloseStatus.class));
        return ws;
    }
}
