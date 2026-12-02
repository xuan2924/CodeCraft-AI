package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.copilot.CopilotTools;
import ai.codecraft.copilot.CopilotTools.ApprovalResult;
import ai.codecraft.copilot.CopilotTools.SubagentOutcome;
import ai.codecraft.copilot.CopilotTools.ToolContext;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileContentView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.sandbox.SandboxGateway;
import ai.codecraft.sandbox.SandboxRouter;
import ai.codecraft.skill.SkillService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CopilotAndExerciseInvariantsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static AppProperties props(String nodes) {
        return new AppProperties(
            "http://localhost:5173",
            "problems",
            "",
            true,
            "admin",
            "admin12345",
            new AppProperties.Sandbox(nodes, "key"),
            new AppProperties.Proxy(Duration.ofMinutes(30), "secret"),
            new AppProperties.Llm(Duration.ofSeconds(10), Duration.ofSeconds(60), 8),
            new AppProperties.Copilot(20, 8, "", "https://api.tavily.com", Duration.ofSeconds(10))
        );
    }

    @Test
    void problemCatalogLoadsAllThreeFlattenedProblemsWithEditableRoots() {
        ProblemCatalog catalog = new ProblemCatalog(props("default@127.0.0.1:9090"), MAPPER);
        var list = catalog.list();
        assertThat(list).extracting(ProblemCatalog.ProblemSummary::id)
            .containsExactlyInAnyOrder("cart-total", "order-settlement-engine", "sliding-window-rate-limiter");
        var cart = catalog.require("cart-total");
        assertThat(cart.summary().editableRoots()).contains("src/main/java", "src/test/java");
        assertThat(cart.summary().baseTestCount()).isEqualTo(8);
        assertThat(cart.summary().challengeTestCount()).isEqualTo(12);
        assertThat(cart.baseReadme()).isNotBlank();
        assertThat(cart.challengeReadme()).isNotBlank();
    }

    @Test
    void sandboxRouterAffinityRoundRobinAndErrorMapping() {
        SandboxRouter router = new SandboxRouter(props("node-a@127.0.0.1:19091,node-b@127.0.0.1:19092"));
        try {
            assertThat(router.pickNodeId()).isEqualTo("node-a");
            assertThat(router.pickNodeId()).isEqualTo("node-b");
            assertThat(router.pickNodeId()).isEqualTo("node-a");
        } finally {
            router.shutdown();
        }

        BusinessException revConflict = SandboxGateway.translate(
            new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("REVISION_CONFLICT: expected 1")));
        assertThat(revConflict.errorCode()).isEqualTo(ErrorCode.REVISION_CONFLICT);

        BusinessException staleFence = SandboxGateway.translate(
            new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("STALE_FENCE: got 1")));
        assertThat(staleFence.errorCode()).isEqualTo(ErrorCode.STALE_CONTROL);

        BusinessException perm = SandboxGateway.translate(
            new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("outside editable roots")));
        assertThat(perm.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    void copilotToolsEnforceReadBeforeEditApprovalAndSubagentReadOnly() {
        ExerciseService exSvc = mock(ExerciseService.class);
        SkillService skillSvc = mock(SkillService.class);
        CopilotTools tools = new CopilotTools(exSvc, skillSvc, HttpClient.newHttpClient(), MAPPER, props("default@127.0.0.1:9090"));

        UUID userId = UUID.randomUUID();
        UUID exId = UUID.randomUUID();
        ExerciseView ex = new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "ASK", Instant.now(), Instant.now());

        Map<String, String> hashes = new ConcurrentHashMap<>();
        ToolContext mainCtx = new ToolContext(userId, ex, 1L, false, hashes,
            (name, args) -> ApprovalResult.rejected("test"), p -> new SubagentOutcome(null, ""));
        ToolContext subCtx = new ToolContext(userId, ex, 1L, true, hashes,
            (name, args) -> ApprovalResult.approved(), p -> new SubagentOutcome(null, ""));

        // 1. Read-Before-Edit blocks edit_file when path was never read
        String editArgs = "{\"path\":\"src/main/java/interview/CartTotal.java\",\"old_text\":\"a\",\"new_text\":\"b\"}";
        var r1 = tools.execute(mainCtx, "edit_file", editArgs);
        assertThat(r1.content()).contains("READ_BEFORE_EDIT");

        // 2. Read file records sha256, then ASK mode rejection blocks mutation cleanly
        when(exSvc.readFile(userId, exId, "src/main/java/interview/CartTotal.java"))
            .thenReturn(new FileContentView("src/main/java/interview/CartTotal.java", "int a = 1;", "hash-1", 1));
        var readRes = tools.execute(mainCtx, "read_file", "{\"path\":\"src/main/java/interview/CartTotal.java\"}");
        assertThat(readRes.content()).contains("hash-1");

        var r2 = tools.execute(mainCtx, "edit_file", editArgs);
        assertThat(r2.content()).contains("REJECTED");
        verify(exSvc, never()).applyChangesInternal(any(), any(), anyLong(), anyLong(), anyString(), any());

        // 3. Subagent is strictly read-only
        var subEdit = tools.execute(subCtx, "edit_file", editArgs);
        assertThat(subEdit.content()).contains("read-only");

        // 4. Progressive skill loading
        when(skillSvc.readEnabledContent(userId, "java-perf")).thenReturn(Optional.of("Use primitive arrays"));
        var sk = tools.execute(subCtx, "read_skill", "{\"name\":\"java-perf\"}");
        assertThat(sk.content()).contains("Use primitive arrays");

        // 5. Auto-approved edit applies batch with observed revision
        ToolContext autoCtx = new ToolContext(
            userId,
            new ExerciseView(exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
                2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now()),
            2L, false, hashes, (name, args) -> ApprovalResult.approved(), p -> new SubagentOutcome(null, ""));
        when(exSvc.applyChangesInternal(eq(userId), eq(exId), eq(2L), eq(1L), anyString(), any()))
            .thenReturn(new FileTreeView(2, List.of("src/main/java/interview/CartTotal.java"),
                Map.of("src/main/java/interview/CartTotal.java", "hash-2"), List.of("src/main/java")));
        var r3 = tools.execute(autoCtx, "edit_file", editArgs);
        assertThat(r3.content()).contains("APPLIED");
        assertThat(hashes.get("src/main/java/interview/CartTotal.java")).isEqualTo("hash-2");
    }

    @Test
    void fileChangedSinceReadIsNotRebaselinedAndRetriesStayRejectedUntilFreshRead() {
        ExerciseService exSvc = mock(ExerciseService.class);
        SkillService skillSvc = mock(SkillService.class);
        CopilotTools tools = new CopilotTools(exSvc, skillSvc, HttpClient.newHttpClient(), MAPPER, props("default@127.0.0.1:9090"));

        UUID userId = UUID.randomUUID();
        UUID exId = UUID.randomUUID();
        ExerciseView ex = new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now());
        String path = "src/main/java/interview/CartTotal.java";
        String editArgs = "{\"path\":\"" + path + "\",\"old_text\":\"int a = 2;\",\"new_text\":\"int a = 3;\"}";
        Map<String, String> hashes = new ConcurrentHashMap<>();
        ToolContext ctx = new ToolContext(userId, ex, 1L, false, hashes,
            (name, args) -> ApprovalResult.approved(), p -> new SubagentOutcome(null, ""));

        when(exSvc.readFile(userId, exId, path))
            .thenReturn(new FileContentView(path, "int a = 1;", "hash-1", 1));
        tools.execute(ctx, "read_file", "{\"path\":\"" + path + "\"}");
        assertThat(hashes.get(path)).isEqualTo("hash-1");

        // External change after read: stale baseline must NOT be silently overwritten
        when(exSvc.readFile(userId, exId, path))
            .thenReturn(new FileContentView(path, "int a = 2;", "hash-2", 2));
        var first = tools.execute(ctx, "edit_file", editArgs);
        assertThat(first.content()).contains("FILE_CHANGED_SINCE_READ");
        var second = tools.execute(ctx, "edit_file", editArgs);
        assertThat(second.content()).contains("FILE_CHANGED_SINCE_READ");
        assertThat(hashes.get(path))
            .as("observed hash must stay at the last explicit read_file baseline")
            .isEqualTo("hash-1");
        verify(exSvc, never()).applyChangesInternal(any(), any(), anyLong(), anyLong(), anyString(), any());

        // Only an explicit fresh read_file re-arms edits
        tools.execute(ctx, "read_file", "{\"path\":\"" + path + "\"}");
        assertThat(hashes.get(path)).isEqualTo("hash-2");
        when(exSvc.applyChangesInternal(eq(userId), eq(exId), eq(1L), eq(2L), anyString(), any()))
            .thenReturn(new FileTreeView(3, List.of(path), Map.of(path, "hash-3"), List.of("src/main/java")));
        var applied = tools.execute(ctx, "edit_file", editArgs);
        assertThat(applied.content()).contains("APPLIED");
    }

    @Test
    void subagentRejectsEveryMutatingToolAndSkillLookupErrorsAreExplicit() {
        ExerciseService exSvc = mock(ExerciseService.class);
        SkillService skillSvc = mock(SkillService.class);
        CopilotTools tools = new CopilotTools(exSvc, skillSvc, HttpClient.newHttpClient(), MAPPER, props("default@127.0.0.1:9090"));

        UUID userId = UUID.randomUUID();
        UUID exId = UUID.randomUUID();
        ExerciseView ex = new ExerciseView(
            exId, userId, "cart-total", "Cart", "default", "ACTIVE", "BASE", 1,
            2700, Instant.now(), null, null, "AUTO", Instant.now(), Instant.now());

        AtomicInteger subagentCalls = new AtomicInteger();
        ToolContext subCtx = new ToolContext(userId, ex, 1L, true, new ConcurrentHashMap<>(),
            (name, args) -> ApprovalResult.approved(), prompt -> {
                subagentCalls.incrementAndGet();
                return new SubagentOutcome(null, "");
            });

        Map<String, String> writeToolArgs = Map.of(
            "edit_file", "{\"path\":\"A.java\",\"old_text\":\"a\",\"new_text\":\"b\"}",
            "write_file", "{\"path\":\"A.java\",\"content\":\"x\"}",
            "bash", "{\"command\":\"rm -rf src\"}",
            "run_tests", "{}",
            "spawn_subagent", "{\"prompt\":\"scan\"}");
        for (Map.Entry<String, String> entry : writeToolArgs.entrySet()) {
            var out = tools.execute(subCtx, entry.getKey(), entry.getValue());
            assertThat(out.content())
                .as("subagent must reject %s", entry.getKey())
                .contains("strictly read-only");
        }
        assertThat(subagentCalls.get()).isZero();
        verify(exSvc, never()).applyChangesInternal(any(), any(), anyLong(), anyLong(), anyString(), any());
        verify(exSvc, never()).runCommandSync(any(), any(), anyLong(), anyString(), anyString());
        verify(exSvc, never()).runTestSync(any(), any(), anyLong());

        when(skillSvc.readEnabledContent(userId, "missing")).thenReturn(Optional.empty());
        var missing = tools.execute(subCtx, "read_skill", "{\"name\":\"missing\"}");
        assertThat(missing.content()).contains("Enabled skill not found: missing");

        String maxContent = "x".repeat(SkillService.MAX_CONTENT_CHARS);
        when(skillSvc.readEnabledContent(userId, "max")).thenReturn(Optional.of(maxContent));
        var loaded = tools.execute(subCtx, "read_skill", "{\"name\":\"max\"}");
        assertThat(loaded.content())
            .as("skill content limit must align with tool output truncation")
            .doesNotContain("[truncated]");
    }

    @Test
    void controlBusDeliversSteerAndStopToLocalListeners() {
        RedisStateService redis = mock(RedisStateService.class);
        ControlBus bus = new ControlBus(redis, MAPPER);
        AtomicReference<String> receivedAction = new AtomicReference<>();
        bus.addListener((exId, node) -> receivedAction.set(node.path("action").asText()));

        UUID exId = UUID.randomUUID();
        bus.deliverLocal(exId, "{\"action\":\"STEER\",\"prompt\":\"switch approach\"}");
        assertThat(receivedAction.get()).isEqualTo("STEER");
    }
}
