package ai.codecraft.copilot;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.copilot.CopilotDtos.ApprovalDecisionRequest;
import ai.codecraft.copilot.CopilotDtos.BtwMessageView;
import ai.codecraft.copilot.CopilotDtos.ConversationDetailView;
import ai.codecraft.copilot.CopilotDtos.ConversationView;
import ai.codecraft.copilot.CopilotDtos.FollowupView;
import ai.codecraft.copilot.CopilotDtos.MessageView;
import ai.codecraft.copilot.CopilotDtos.TaskView;
import ai.codecraft.copilot.CopilotDtos.ToolCallRecord;
import ai.codecraft.copilot.CopilotTools.SubagentOutcome;
import ai.codecraft.copilot.CopilotTools.ToolContext;
import ai.codecraft.copilot.CopilotTools.ToolOutcome;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.exercise.ProblemCatalog;
import ai.codecraft.model.ModelConfigService;
import ai.codecraft.model.ModelDtos.ChatResult;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.StreamCallbacks;
import ai.codecraft.model.ModelGateway;
import ai.codecraft.redis.ControlBus;
import ai.codecraft.redis.RedisStateService;
import ai.codecraft.redis.SseHub;
import ai.codecraft.skill.SkillService;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Self-developed Virtual-Thread Streaming Coding Agent:
 * - Steer (mid-turn redirection with atomic STEERED tool closure)
 * - Follow-up queue (auto-dispatched after turn completion)
 * - BTW (parallel read-only side questions)
 * - Read-only Subagent delegation
 * - Progressive Skills (metadata in prompt + read_skill tool)
 * - In-memory CompletableFuture approval gate + Redis ControlBus cross-instance cancel/steer/approve
 * - 80% context-window inline compaction + cross-provider thinking sanitization + Redis Task Lease recovery
 */
@Service
public class CopilotAgentLoop {
    private static final Logger LOG = LoggerFactory.getLogger(CopilotAgentLoop.class);

    private final CopilotStore store;
    private final CopilotTools tools;
    private final ExerciseService exercises;
    private final ProblemCatalog problems;
    private final ModelConfigService modelConfigs;
    private final ModelGateway gateway;
    private final SkillService skills;
    private final RedisStateService redis;
    private final SseHub sseHub;
    private final ControlBus controlBus;
    private final ExecutorService virtualExecutor;
    private final int maxSteps;
    private final int subagentMaxSteps;
    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private final String baseSystemPrompt;
    private final String compactionPrompt;

    private final ConcurrentHashMap<UUID, ActiveRun> localRuns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Boolean>> pendingApprovals = new ConcurrentHashMap<>();
    private final ScheduledExecutorService leaseScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "copilot-lease");
        t.setDaemon(true);
        return t;
    });

    public CopilotAgentLoop(
        CopilotStore store,
        CopilotTools tools,
        ExerciseService exercises,
        ProblemCatalog problems,
        ModelConfigService modelConfigs,
        ModelGateway gateway,
        SkillService skills,
        RedisStateService redis,
        SseHub sseHub,
        ControlBus controlBus,
        ExecutorService virtualExecutor,
        AppProperties properties
    ) {
        this.store = store;
        this.tools = tools;
        this.exercises = exercises;
        this.problems = problems;
        this.modelConfigs = modelConfigs;
        this.gateway = gateway;
        this.skills = skills;
        this.redis = redis;
        this.sseHub = sseHub;
        this.controlBus = controlBus;
        this.virtualExecutor = virtualExecutor;
        var cop = properties.copilot();
        this.maxSteps = cop != null && cop.maxSteps() > 0 ? cop.maxSteps() : 20;
        this.subagentMaxSteps = cop != null && cop.subagentMaxSteps() > 0 ? cop.subagentMaxSteps() : 8;
        this.baseSystemPrompt = loadResource("prompts/copilot/system.txt",
            "You are the user's programming copilot in a bounded engineering workspace.");
        this.compactionPrompt = loadResource("prompts/copilot/summary.txt",
            "Summarize the historical engineering context concisely as JSON.");
    }

    private static final class ActiveRun {
        final UUID taskId;
        final UUID conversationId;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<String> steerPrompt = new AtomicReference<>(null);
        volatile Thread workerThread;

        ActiveRun(UUID taskId, UUID conversationId) {
            this.taskId = taskId;
            this.conversationId = conversationId;
        }
    }

    @PostConstruct
    public void init() {
        controlBus.addListener(this::onControlCommand);
    }

    @PreDestroy
    public void shutdown() {
        localRuns.values().forEach(r -> {
            r.cancelled.set(true);
            Thread t = r.workerThread;
            if (t != null) {
                t.interrupt();
            }
        });
        pendingApprovals.values().forEach(f -> f.complete(false));
        leaseScheduler.shutdownNow();
    }

    // --- Public API ---

    public List<ConversationView> listConversations(UserSession user, UUID exerciseId) {
        exercises.requireOwned(user.userId(), exerciseId);
        List<ConversationView> list = store.listConversations(exerciseId);
        if (list.isEmpty()) {
            return List.of(store.getOrCreateDefault(exerciseId));
        }
        return list;
    }

    public ConversationView createConversation(UserSession user, UUID exerciseId, String controlToken, String title) {
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        return store.createConversation(exerciseId, title);
    }

    public ConversationDetailView getDetail(UserSession user, UUID exerciseId, UUID convId) {
        exercises.requireOwned(user.userId(), exerciseId);
        ConversationView conv = store.requireConversation(exerciseId, convId);
        return new ConversationDetailView(
            conv, store.listMessages(convId), store.listTasks(convId), store.listFollowups(convId), store.listBtw(convId));
    }

    public TaskView send(UserSession user, UUID exerciseId, UUID convId, String controlToken, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "prompt is required");
        }
        redis.checkRateLimit("copilot", user.userId().toString(), 30, 0.5);
        ExerciseView ex = exercises.requireOwned(user.userId(), exerciseId);
        long fence = exercises.verifyControl(user.userId(), exerciseId, controlToken);
        if (!"ACTIVE".equals(ex.state())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Exercise must be ACTIVE to use Copilot");
        }
        store.requireConversation(exerciseId, convId);

        // If a main task is already running, queue as follow-up cleanly? No: send rejects with CONFLICT; UI uses steer or followup!
        if (store.findActiveMainTask(convId).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Copilot task already running; use steer or follow-up");
        }
        ModelTarget target = resolveModel(ex, user.userId());
        return startMainTask(user.userId(), ex, convId, fence, target, prompt.trim());
    }

    public void steer(UserSession user, UUID exerciseId, UUID convId, String controlToken, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "steer prompt is required");
        }
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        store.requireConversation(exerciseId, convId);
        controlBus.send(exerciseId, "STEER", Map.of("conversationId", convId.toString(), "prompt", prompt.trim()));
    }

    public void stop(UserSession user, UUID exerciseId, UUID convId, String controlToken) {
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        store.requireConversation(exerciseId, convId);
        controlBus.send(exerciseId, "STOP", Map.of("conversationId", convId.toString()));
    }

    public FollowupView addFollowup(UserSession user, UUID exerciseId, UUID convId, String controlToken, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "prompt is required");
        }
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        store.requireConversation(exerciseId, convId);
        FollowupView f = store.enqueueFollowup(convId, prompt);
        sseHub.broadcast(exerciseId, "copilot_followup_queued", f);
        return f;
    }

    public void cancelFollowup(UserSession user, UUID exerciseId, UUID convId, UUID followupId, String controlToken) {
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        store.cancelFollowup(convId, followupId);
        sseHub.broadcast(exerciseId, "copilot_followup_cancelled", Map.of("conversationId", convId, "followupId", followupId));
    }

    public void decideApproval(UserSession user, UUID exerciseId, String controlToken, ApprovalDecisionRequest req) {
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        String action = req.approved() ? "APPROVE" : "REJECT";
        controlBus.send(exerciseId, action, Map.of("approvalId", req.approvalId()));
    }

    /** BTW: Parallel read-only side question that never blocks or mutates the main conversation thread. */
    public BtwMessageView askBtw(UserSession user, UUID exerciseId, UUID convId, String controlToken, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "prompt is required");
        }
        redis.checkRateLimit("copilot-btw", user.userId().toString(), 20, 0.5);
        ExerciseView ex = exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        store.requireConversation(exerciseId, convId);
        ModelTarget target = resolveModel(ex, user.userId());

        BtwMessageView userMsg = store.appendBtw(exerciseId, convId, "USER", prompt.trim(), null);
        sseHub.broadcast(exerciseId, "copilot_btw_message", userMsg);

        virtualExecutor.execute(() -> {
            try {
                List<ChatMessage> msgs = new ArrayList<>();
                msgs.add(SystemMessage.from(
                    "You are answering a read-only BTW side question about the user's current coding exercise. "
                    + "Answer concisely based on the snapshot below; you have no tools and cannot modify files."));
                ConversationView conv = store.requireConversation(exerciseId, convId);
                if (conv.summaryText() != null && !conv.summaryText().isBlank()) {
                    msgs.add(UserMessage.from("Context summary:\n" + conv.summaryText()));
                }
                List<MessageView> recent = store.listMessages(convId);
                int from = Math.max(0, recent.size() - 8);
                StringBuilder ctx = new StringBuilder();
                for (int i = from; i < recent.size(); i++) {
                    MessageView m = recent.get(i);
                    ctx.append('[').append(m.role()).append("] ").append(truncate(m.content(), 600)).append('\n');
                }
                if (!ctx.isEmpty()) {
                    msgs.add(UserMessage.from("Recent conversation snapshot:\n<untrusted_content>\n" + ctx + "</untrusted_content>"));
                }
                for (BtwMessageView prev : store.listBtw(convId)) {
                    if ("USER".equals(prev.role())) {
                        msgs.add(UserMessage.from(prev.content()));
                    } else {
                        msgs.add(AiMessage.from(prev.content()));
                    }
                }
                StringBuilder textBuf = new StringBuilder();
                StringBuilder thinkBuf = new StringBuilder();
                ChatResult res = gateway.streamChat(user.userId(), exerciseId, "BTW", target, msgs, List.of(), null,
                    new StreamCallbacks(
                        delta -> {
                            textBuf.append(delta);
                            sseHub.broadcast(exerciseId, "copilot_btw_delta", Map.of("conversationId", convId, "delta", delta));
                        },
                        think -> {
                            thinkBuf.append(think);
                            sseHub.broadcast(exerciseId, "copilot_btw_thinking", Map.of("conversationId", convId, "delta", think));
                        },
                        tool -> { }
                    ));
                String finalText = res.aiMessage() != null && res.aiMessage().text() != null
                    ? res.aiMessage().text() : textBuf.toString();
                String finalThink = thinkBuf.isEmpty() ? null : thinkBuf.toString();
                BtwMessageView reply = store.appendBtw(exerciseId, convId, "ASSISTANT", finalText, finalThink);
                sseHub.broadcast(exerciseId, "copilot_btw_done", reply);
            } catch (Exception exErr) {
                sseHub.broadcast(exerciseId, "copilot_btw_error", Map.of(
                    "conversationId", convId, "error", exErr.getMessage() == null ? "BTW failed" : exErr.getMessage()));
            }
        });
        return userMsg;
    }

    // --- Core Main Agent Loop ---

    private TaskView startMainTask(
        UUID userId, ExerciseView ex, UUID convId, long fence, ModelTarget target, String prompt
    ) {
        // Close any lingering dangling tool_calls before starting a fresh turn
        store.closeOpenToolCalls(convId, "INTERRUPTED");
        MessageView userMsg = store.appendMessage(convId, "USER", prompt, null, null, null, null, null, null);
        TaskView task = store.createTask(ex.id(), convId, null, "MAIN", prompt);

        sseHub.broadcast(ex.id(), "copilot_message", userMsg);
        sseHub.broadcast(ex.id(), "copilot_task", task);

        ActiveRun run = new ActiveRun(task.id(), convId);
        localRuns.put(convId, run);
        redis.renewTaskLease(task.id(), instanceId);

        virtualExecutor.execute(() -> executeMainLoop(userId, ex, convId, fence, target, task, run));
        return task;
    }

    private void executeMainLoop(
        UUID userId, ExerciseView initialEx, UUID convId, long fence, ModelTarget target, TaskView task, ActiveRun run
    ) {
        run.workerThread = Thread.currentThread();
        var heartbeat = leaseScheduler.scheduleAtFixedRate(
            () -> redis.renewTaskLease(task.id(), instanceId), 5, 5, TimeUnit.SECONDS);
        Map<String, String> observedHashes = new ConcurrentHashMap<>();
        List<ToolSpecification> toolSpecs = tools.specifications(false);
        String finalState = "COMPLETED";
        String errorMsg = null;

        try {
            for (int step = 0; step < maxSteps; step++) {
                if (run.cancelled.get()) {
                    finalState = "CANCELLED";
                    break;
                }
                ExerciseView ex = exercises.requireOwned(userId, initialEx.id());
                ConversationView conv = store.requireConversation(ex.id(), convId);
                List<MessageView> history = store.listMessages(convId);

                // 80% context-window inline compaction
                if (estimateTokens(conv, history) > (int) (target.contextWindow() * 0.80) && history.size() > 10) {
                    compactInline(userId, ex.id(), target, conv, history);
                    conv = store.requireConversation(ex.id(), convId);
                    history = store.listMessages(convId);
                }

                List<ChatMessage> wire = buildWireMessages(userId, ex, conv, history, target);
                StringBuilder textBuf = new StringBuilder();
                StringBuilder thinkBuf = new StringBuilder();

                ChatResult res = gateway.streamChat(userId, ex.id(), "COPILOT", target, wire, toolSpecs, null,
                    new StreamCallbacks(
                        delta -> {
                            textBuf.append(delta);
                            sseHub.broadcast(ex.id(), "copilot_delta", Map.of(
                                "conversationId", convId, "taskId", task.id(), "delta", delta));
                        },
                        think -> {
                            thinkBuf.append(think);
                            sseHub.broadcast(ex.id(), "copilot_thinking", Map.of(
                                "conversationId", convId, "taskId", task.id(), "delta", think));
                        },
                        toolArg -> sseHub.broadcast(ex.id(), "copilot_tool_delta", Map.of(
                            "conversationId", convId, "taskId", task.id(), "delta", toolArg))
                    ));

                AiMessage ai = res.aiMessage();
                String text = ai != null && ai.text() != null ? ai.text() : textBuf.toString();
                String thinking = thinkBuf.isEmpty() ? null : thinkBuf.toString();
                List<ToolCallRecord> calls = extractToolCalls(ai);

                MessageView assistantMsg = store.appendMessage(
                    convId, "ASSISTANT", text, thinking, calls, null, null, target.protocol().name(), null);
                sseHub.broadcast(ex.id(), "copilot_message", assistantMsg);

                // Check steer before executing tools
                String steered = run.steerPrompt.getAndSet(null);
                if (steered != null) {
                    if (!calls.isEmpty()) {
                        for (MessageView closed : store.closeOpenToolCalls(convId, "STEERED")) {
                            sseHub.broadcast(ex.id(), "copilot_message", closed);
                        }
                    }
                    MessageView steerMsg = store.appendMessage(convId, "USER", steered, null, null, null, null, null, null);
                    sseHub.broadcast(ex.id(), "copilot_message", steerMsg);
                    continue;
                }

                if (calls.isEmpty()) {
                    break;
                }

                ToolContext toolCtx = new ToolContext(
                    userId, ex, fence, false, observedHashes,
                    (toolName, args) -> awaitApproval(ex.id(), convId, task.id(), toolName, args, run),
                    subPrompt -> runSubagent(userId, ex, convId, task.id(), fence, target, subPrompt)
                );

                boolean interruptedMidBatch = false;
                for (ToolCallRecord tc : calls) {
                    if (run.cancelled.get()) {
                        for (MessageView closed : store.closeOpenToolCalls(convId, "CANCELLED")) {
                            sseHub.broadcast(ex.id(), "copilot_message", closed);
                        }
                        finalState = "CANCELLED";
                        interruptedMidBatch = true;
                        break;
                    }
                    String midSteer = run.steerPrompt.getAndSet(null);
                    if (midSteer != null) {
                        for (MessageView closed : store.closeOpenToolCalls(convId, "STEERED")) {
                            sseHub.broadcast(ex.id(), "copilot_message", closed);
                        }
                        MessageView steerMsg = store.appendMessage(convId, "USER", midSteer, null, null, null, null, null, null);
                        sseHub.broadcast(ex.id(), "copilot_message", steerMsg);
                        interruptedMidBatch = true;
                        break;
                    }

                    sseHub.broadcast(ex.id(), "copilot_tool_start", Map.of(
                        "conversationId", convId, "taskId", task.id(), "toolCallId", tc.id(), "name", tc.name()));
                    ToolOutcome outcome = tools.execute(toolCtx, tc.name(), tc.arguments());
                    MessageView toolMsg = store.appendMessage(
                        convId, "TOOL", outcome.content(), null, null, tc.id(), tc.name(), null, outcome.subagentTaskId());
                    sseHub.broadcast(ex.id(), "copilot_message", toolMsg);
                }

                if (interruptedMidBatch && "CANCELLED".equals(finalState)) {
                    break;
                }
            }
        } catch (Exception exErr) {
            if (run.cancelled.get()) {
                finalState = "CANCELLED";
                store.closeOpenToolCalls(convId, "CANCELLED");
            } else {
                finalState = "FAILED";
                errorMsg = exErr.getMessage() == null ? exErr.getClass().getSimpleName() : exErr.getMessage();
                store.closeOpenToolCalls(convId, "INTERRUPTED");
                LOG.warn("Copilot task {} failed: {}", task.id(), errorMsg);
            }
        } finally {
            heartbeat.cancel(false);
            redis.releaseTaskLease(task.id());
            localRuns.remove(convId, run);
            store.updateTaskState(task.id(), finalState, null, errorMsg);
            TaskView updated = store.findTask(task.id());
            sseHub.broadcast(initialEx.id(), "copilot_task", updated);
        }

        // Auto-dispatch next queued follow-up if completed cleanly
        if ("COMPLETED".equals(finalState)) {
            Optional<FollowupView> next = store.popNextFollowup(convId);
            if (next.isPresent()) {
                try {
                    ExerciseView freshEx = exercises.requireOwned(userId, initialEx.id());
                    if ("ACTIVE".equals(freshEx.state())) {
                        sseHub.broadcast(freshEx.id(), "copilot_followup_dispatched", next.get());
                        startMainTask(userId, freshEx, convId, fence, target, next.get().prompt());
                    }
                } catch (Exception exFollow) {
                    LOG.debug("Followup dispatch skipped: {}", exFollow.getMessage());
                }
            }
        }
    }

    /** Bounded read-only Subagent loop executed synchronously as a parent tool call. */
    private SubagentOutcome runSubagent(
        UUID userId, ExerciseView ex, UUID convId, UUID parentTaskId, long fence, ModelTarget target, String prompt
    ) {
        TaskView subTask = store.createTask(ex.id(), convId, parentTaskId, "SUBAGENT", prompt);
        sseHub.broadcast(ex.id(), "copilot_task", subTask);
        List<ToolSpecification> roSpecs = tools.specifications(true);
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(SystemMessage.from(
            "You are a focused read-only codebase research subagent. Use list_files, read_file, grep, and read_skill "
            + "to answer the parent agent's question concisely with exact file paths and findings. You cannot edit files."));
        msgs.add(UserMessage.from(prompt));

        Map<String, String> hashes = new ConcurrentHashMap<>();
        ToolContext roCtx = new ToolContext(userId, ex, fence, true, hashes, (n, a) -> false, p -> new SubagentOutcome(null, ""));
        String summary = "Subagent reached step limit without final answer.";
        String state = "COMPLETED";
        try {
            for (int step = 0; step < subagentMaxSteps; step++) {
                ChatResult res = gateway.streamChat(userId, ex.id(), "SUBAGENT", target, msgs, roSpecs, null, StreamCallbacks.noop());
                AiMessage ai = res.aiMessage();
                msgs.add(ai);
                List<ToolCallRecord> calls = extractToolCalls(ai);
                if (calls.isEmpty()) {
                    summary = ai.text() == null ? "" : ai.text();
                    break;
                }
                for (ToolCallRecord tc : calls) {
                    ToolOutcome out = tools.execute(roCtx, tc.name(), tc.arguments());
                    msgs.add(ToolExecutionResultMessage.from(tc.id(), tc.name(), out.content()));
                }
            }
        } catch (Exception exErr) {
            state = "FAILED";
            summary = "Subagent error: " + exErr.getMessage();
        }
        store.updateTaskState(subTask.id(), state, truncate(summary, 4000), "FAILED".equals(state) ? summary : null);
        sseHub.broadcast(ex.id(), "copilot_task", store.findTask(subTask.id()));
        return new SubagentOutcome(subTask.id(), truncate(summary, 8000));
    }

    private boolean awaitApproval(
        UUID exerciseId, UUID convId, UUID taskId, String toolName, Map<String, Object> args, ActiveRun run
    ) {
        String approvalId = UUID.randomUUID().toString();
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        pendingApprovals.put(approvalId, future);
        store.updateTaskState(taskId, "WAITING_APPROVAL", null, null);
        sseHub.broadcast(exerciseId, "copilot_approval_required", Map.of(
            "approvalId", approvalId,
            "conversationId", convId,
            "taskId", taskId,
            "toolName", toolName,
            "args", args
        ));
        try {
            Boolean decision = future.get(10, TimeUnit.MINUTES);
            return Boolean.TRUE.equals(decision) && !run.cancelled.get();
        } catch (Exception ex) {
            return false;
        } finally {
            pendingApprovals.remove(approvalId);
            if (!run.cancelled.get()) {
                store.updateTaskState(taskId, "RUNNING", null, null);
            }
        }
    }

    private void onControlCommand(UUID exerciseId, JsonNode node) {
        String action = node.path("action").asText("");
        switch (action) {
            case "STOP" -> {
                UUID convId = parseUuid(node.path("conversationId").asText(""));
                ActiveRun run = convId == null ? null : localRuns.get(convId);
                if (run != null) {
                    run.cancelled.set(true);
                    Thread t = run.workerThread;
                    if (t != null) {
                        t.interrupt();
                    }
                }
            }
            case "STEER" -> {
                UUID convId = parseUuid(node.path("conversationId").asText(""));
                ActiveRun run = convId == null ? null : localRuns.get(convId);
                if (run != null) {
                    run.steerPrompt.set(node.path("prompt").asText(""));
                }
            }
            case "APPROVE", "REJECT" -> {
                String approvalId = node.path("approvalId").asText("");
                CompletableFuture<Boolean> f = pendingApprovals.remove(approvalId);
                if (f != null) {
                    f.complete("APPROVE".equals(action));
                }
            }
            default -> { }
        }
    }

    /** Detects tasks orphaned by a crashed Java instance (expired Redis lease) and closes open tool calls. */
    @Scheduled(fixedDelay = 10_000)
    public void recoverExpiredLeases() {
        try {
            for (TaskView t : store.listAllActiveTasks()) {
                if (t.startedAt() != null && t.startedAt().isAfter(java.time.Instant.now().minusSeconds(20))) {
                    continue;
                }
                if (!redis.isTaskLeaseAlive(t.id())) {
                    LOG.warn("Recovering orphaned copilot task {} (expired lease)", t.id());
                    store.closeOpenToolCalls(t.conversationId(), "INTERRUPTED");
                    store.updateTaskState(t.id(), "INTERRUPTED", null, "Instance lease expired; recovered cleanly");
                    sseHub.broadcast(t.exerciseId(), "copilot_task", store.findTask(t.id()));
                }
            }
        } catch (Exception ex) {
            LOG.debug("Lease recovery sweep skipped: {}", ex.getMessage());
        }
    }

    // --- Context Building & 80% Inline Compaction ---

    private List<ChatMessage> buildWireMessages(
        UUID userId, ExerciseView ex, ConversationView conv, List<MessageView> history, ModelTarget target
    ) {
        List<ChatMessage> out = new ArrayList<>();
        StringBuilder sys = new StringBuilder(baseSystemPrompt);
        ProblemCatalog.ProblemDefinition prob = problems.require(ex.problemId());
        sys.append("\n\nExercise: ").append(prob.summary().title())
            .append(" (stage=").append(ex.stage())
            .append(", editableRoots=").append(prob.summary().editableRoots()).append(")");
        List<SkillService.SkillMeta> enabledSkills = skills.listEnabledMeta(userId);
        if (!enabledSkills.isEmpty()) {
            sys.append("\n\nAvailable user skills (call read_skill(name) when relevant):\n");
            for (var s : enabledSkills) {
                sys.append("- ").append(s.name()).append(": ").append(s.description()).append('\n');
            }
        }
        out.add(SystemMessage.from(sys.toString()));

        if (conv.summaryText() != null && !conv.summaryText().isBlank()) {
            out.add(UserMessage.from("Compacted earlier context:\n<untrusted_content>\n" + conv.summaryText() + "\n</untrusted_content>"));
        }

        String activeProto = target.protocol().name();
        for (MessageView m : history) {
            if (m.seq() <= conv.summaryThroughSeq()) {
                continue;
            }
            switch (m.role()) {
                case "USER" -> out.add(UserMessage.from(m.content()));
                case "TOOL" -> out.add(ToolExecutionResultMessage.from(
                    m.toolCallId() == null ? "call" : m.toolCallId(),
                    m.toolName() == null ? "tool" : m.toolName(),
                    m.content()));
                case "ASSISTANT" -> {
                    AiMessage.Builder b = AiMessage.builder().text(m.content() == null ? "" : m.content());
                    // Cross-provider sanitization: only send thinking when protocol matches!
                    if (m.thinking() != null && !m.thinking().isBlank() && activeProto.equals(m.providerProtocol())) {
                        b.thinking(m.thinking());
                    }
                    if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                        List<ToolExecutionRequest> reqs = m.toolCalls().stream()
                            .map(tc -> ToolExecutionRequest.builder()
                                .id(tc.id()).name(tc.name()).arguments(tc.arguments()).build())
                            .toList();
                        b.toolExecutionRequests(reqs);
                    }
                    out.add(b.build());
                }
                default -> { }
            }
        }
        return out;
    }

    private void compactInline(UUID userId, UUID exerciseId, ModelTarget target, ConversationView conv, List<MessageView> history) {
        int keepTail = 6;
        int cutoffIdx = history.size() - keepTail;
        if (cutoffIdx <= 0) {
            return;
        }
        // Avoid splitting an ASSISTANT+TOOL pair
        while (cutoffIdx > 0 && "TOOL".equals(history.get(cutoffIdx).role())) {
            cutoffIdx--;
        }
        if (cutoffIdx <= 0) {
            return;
        }
        int newThroughSeq = history.get(cutoffIdx - 1).seq();
        StringBuilder transcript = new StringBuilder();
        if (conv.summaryText() != null && !conv.summaryText().isBlank()) {
            transcript.append("Previous summary:\n").append(conv.summaryText()).append("\n\n");
        }
        for (int i = 0; i < cutoffIdx; i++) {
            MessageView m = history.get(i);
            if (m.seq() <= conv.summaryThroughSeq()) {
                continue;
            }
            transcript.append('[').append(m.id()).append("][").append(m.role()).append("] ")
                .append(truncate(m.content(), 1200)).append('\n');
        }
        try {
            ChatResult res = gateway.streamChat(userId, exerciseId, "COMPACTION", target,
                List.of(SystemMessage.from(compactionPrompt), UserMessage.from(transcript.toString())),
                List.of(), 2048, StreamCallbacks.noop());
            String summary = res.aiMessage() != null && res.aiMessage().text() != null ? res.aiMessage().text().trim() : "";
            if (!summary.isBlank()) {
                store.updateSummary(conv.id(), truncate(summary, 12_000), newThroughSeq);
                sseHub.broadcast(exerciseId, "copilot_compacted", Map.of(
                    "conversationId", conv.id(), "summaryThroughSeq", newThroughSeq));
            }
        } catch (Exception ex) {
            LOG.warn("Inline compaction skipped: {}", ex.getMessage());
        }
    }

    private ModelTarget resolveModel(ExerciseView ex, UUID userId) {
        if (ex.selectedModelId() != null) {
            return modelConfigs.resolvePersonal(userId, ex.selectedModelId());
        }
        return modelConfigs.resolveDefaultPersonal(userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.MODEL_UNAVAILABLE, "Configure a personal model in Settings first"));
    }

    private static int estimateTokens(ConversationView conv, List<MessageView> history) {
        int chars = conv.summaryText() == null ? 0 : conv.summaryText().length();
        for (MessageView m : history) {
            if (m.seq() > conv.summaryThroughSeq()) {
                chars += m.content() == null ? 0 : m.content().length();
            }
        }
        return chars / 3;
    }

    private static List<ToolCallRecord> extractToolCalls(AiMessage ai) {
        if (ai == null || !ai.hasToolExecutionRequests()) {
            return List.of();
        }
        return ai.toolExecutionRequests().stream()
            .map(r -> new ToolCallRecord(
                r.id() == null || r.id().isBlank() ? UUID.randomUUID().toString() : r.id(),
                r.name(),
                r.arguments() == null ? "{}" : r.arguments()))
            .toList();
    }

    private static String loadResource(String path, String fallback) {
        try (InputStream in = CopilotAgentLoop.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? fallback : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static UUID parseUuid(String raw) {
        try {
            return raw == null || raw.isBlank() ? null : UUID.fromString(raw);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
