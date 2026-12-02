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
import ai.codecraft.copilot.CopilotDtos.PendingApprovalView;
import ai.codecraft.copilot.CopilotDtos.TaskView;
import ai.codecraft.copilot.CopilotDtos.ToolCallRecord;
import ai.codecraft.copilot.CopilotStore.BatchCommitResult;
import ai.codecraft.copilot.CopilotStore.MainRecoveryResult;
import ai.codecraft.copilot.CopilotStore.StartedMainTask;
import ai.codecraft.copilot.CopilotStore.ToolResultDraft;
import ai.codecraft.copilot.CopilotTools.ApprovalResult;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Pattern;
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
    /** LangChain4j attribute key used by the Anthropic mapper to round-trip thinking blocks. */
    static final String THINKING_SIGNATURE_ATTRIBUTE = "thinking_signature";
    static final int MAX_BTW_PROMPT_CHARS = 4_096;
    static final int MAX_ACTIVE_BTW_PER_CONVERSATION = 1;
    private static final Pattern UNTRUSTED_CLOSE_TAG =
        Pattern.compile("(?i)</\\s*untrusted_content\\s*>");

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
    private final Clock clock;
    private final Duration leaseHeartbeatInterval;
    private final int maxSteps;
    private final int subagentMaxSteps;
    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private final String baseSystemPrompt;
    private final String compactionPrompt;

    private final ConcurrentHashMap<UUID, ActiveRun> localRuns = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<Void>> inFlightRuns = ConcurrentHashMap.newKeySet();
    private final Set<BtwRun> inFlightBtw = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, AtomicInteger> btwSlots = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, PendingApproval> pendingApprovals = new ConcurrentHashMap<>();

    private record PendingApproval(
        UUID conversationId,
        UUID taskId,
        String toolName,
        Map<String, Object> args,
        CompletableFuture<ApprovalResult> future
    ) {}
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
        AppProperties properties,
        Clock clock
    ) {
        this(store, tools, exercises, problems, modelConfigs, gateway, skills, redis, sseHub,
            controlBus, virtualExecutor, properties, clock, Duration.ofSeconds(5));
    }

    CopilotAgentLoop(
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
        AppProperties properties,
        Clock clock,
        Duration leaseHeartbeatInterval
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
        this.clock = clock;
        this.leaseHeartbeatInterval = leaseHeartbeatInterval;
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
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile Thread workerThread;

        ActiveRun(UUID taskId, UUID conversationId) {
            this.taskId = taskId;
            this.conversationId = conversationId;
        }
    }

    private static final class BtwRun {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile Thread workerThread;
    }

    record SubagentRunResult(SubagentOutcome outcome, List<ChatMessage> transcript) {}

    @PostConstruct
    public void init() {
        controlBus.addListener(this::onControlCommand);
    }

    @PreDestroy
    public void shutdown() {
        shutdown(Duration.ofSeconds(10));
    }

    void shutdown(Duration timeout) {
        shuttingDown.set(true);
        localRuns.values().forEach(r -> {
            r.cancelled.set(true);
            Thread t = r.workerThread;
            if (t != null) {
                t.interrupt();
            }
        });
        inFlightBtw.forEach(b -> {
            b.cancelled.set(true);
            Thread t = b.workerThread;
            if (t != null) {
                t.interrupt();
            }
        });
        pendingApprovals.values().forEach(p -> p.future().complete(ApprovalResult.cancelled()));
        leaseScheduler.shutdownNow();

        List<CompletableFuture<Void>> pending = new ArrayList<>(inFlightRuns);
        inFlightBtw.forEach(b -> pending.add(b.done));
        if (!pending.isEmpty()) {
            try {
                CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new))
                    .get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                LOG.warn("Timed out waiting for {} copilot virtual thread(s) during shutdown", pending.size());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                LOG.debug("Copilot shutdown await completed with exception: {}", ex.getMessage());
            }
        }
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
        PendingApprovalView pending = pendingApprovals.entrySet().stream()
            .filter(entry -> entry.getValue().conversationId().equals(convId))
            .findFirst()
            .map(entry -> new PendingApprovalView(
                entry.getKey(),
                entry.getValue().conversationId(),
                entry.getValue().taskId(),
                entry.getValue().toolName(),
                entry.getValue().args()))
            .orElse(null);
        return new ConversationDetailView(
            conv,
            store.listMessages(convId),
            store.listTasks(convId),
            store.listFollowups(convId),
            store.listBtw(convId),
            pending);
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
        if (req == null || req.approvalId() == null || req.approvalId().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "approvalId is required");
        }
        exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        String action = req.approved() ? "APPROVE" : "REJECT";
        controlBus.send(exerciseId, action, Map.of(
            "approvalId", req.approvalId(),
            "reason", req.reason() == null ? "" : req.reason()));
    }

    /** BTW: Parallel read-only side question that never blocks or mutates the main conversation thread. */
    public BtwMessageView askBtw(UserSession user, UUID exerciseId, UUID convId, String controlToken, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "prompt is required");
        }
        if (prompt.trim().length() > MAX_BTW_PROMPT_CHARS) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "BTW prompt exceeds " + MAX_BTW_PROMPT_CHARS + " characters");
        }
        if (shuttingDown.get()) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Server is shutting down");
        }
        redis.checkRateLimit("copilot-btw", user.userId().toString(), 20, 0.5);
        ExerciseView ex = exercises.requireOwned(user.userId(), exerciseId);
        exercises.verifyControl(user.userId(), exerciseId, controlToken);
        store.requireConversation(exerciseId, convId);
        ModelTarget target = resolveModel(ex, user.userId());

        if (!tryAcquireBtwSlot(convId)) {
            throw new BusinessException(ErrorCode.CONFLICT,
                "A BTW question is already running in this conversation; wait for it to finish");
        }
        BtwMessageView userMsg;
        try {
            userMsg = store.appendBtw(exerciseId, convId, "USER", prompt.trim(), null);
        } catch (RuntimeException exAppend) {
            releaseBtwSlot(convId);
            throw exAppend;
        }
        String requestId = userMsg.id().toString();
        sseHub.broadcast(exerciseId, "copilot_btw_message", userMsg);

        BtwRun btwRun = new BtwRun();
        inFlightBtw.add(btwRun);
        try {
            virtualExecutor.execute(() -> {
                btwRun.workerThread = Thread.currentThread();
                try {
                    if (btwRun.cancelled.get() || shuttingDown.get()) {
                        return;
                    }
                    List<ChatMessage> msgs = new ArrayList<>();
                    msgs.add(SystemMessage.from(
                        "You are answering a read-only BTW side question about the user's current coding exercise. "
                        + "Answer concisely based on the snapshot below; you have no tools and cannot modify files."));
                    ConversationView conv = store.requireConversation(exerciseId, convId);
                    if (conv.summaryText() != null && !conv.summaryText().isBlank()) {
                        msgs.add(UserMessage.from("Context summary:\n" + untrusted(conv.summaryText())));
                    }
                    List<MessageView> recent = store.listMessages(convId);
                    int from = Math.max(0, recent.size() - 8);
                    StringBuilder ctx = new StringBuilder();
                    for (int i = from; i < recent.size(); i++) {
                        MessageView m = recent.get(i);
                        ctx.append('[').append(m.role()).append("] ").append(truncate(m.content(), 600)).append('\n');
                    }
                    if (!ctx.isEmpty()) {
                        msgs.add(UserMessage.from("Recent conversation snapshot:\n" + untrusted(ctx.toString())));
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
                                sseHub.broadcast(exerciseId, "copilot_btw_delta", Map.of(
                                    "conversationId", convId, "requestId", requestId, "delta", delta));
                            },
                            think -> {
                                thinkBuf.append(think);
                                sseHub.broadcast(exerciseId, "copilot_btw_thinking", Map.of(
                                    "conversationId", convId, "requestId", requestId, "delta", think));
                            },
                            tool -> { }
                        ));
                    if (btwRun.cancelled.get() || shuttingDown.get()) {
                        return;
                    }
                    String finalText = res.aiMessage() != null && res.aiMessage().text() != null
                        ? res.aiMessage().text() : textBuf.toString();
                    String finalThink = thinkBuf.isEmpty() ? null : thinkBuf.toString();
                    BtwMessageView reply = store.appendBtw(exerciseId, convId, "ASSISTANT", finalText, finalThink);
                    sseHub.broadcast(exerciseId, "copilot_btw_done", reply);
                } catch (Exception exErr) {
                    if (!btwRun.cancelled.get() && !shuttingDown.get()) {
                        sseHub.broadcast(exerciseId, "copilot_btw_error", Map.of(
                            "conversationId", convId,
                            "requestId", requestId,
                            "error", exErr.getMessage() == null ? "BTW failed" : exErr.getMessage()));
                    }
                } finally {
                    Thread.interrupted();
                    inFlightBtw.remove(btwRun);
                    releaseBtwSlot(convId);
                    btwRun.done.complete(null);
                }
            });
        } catch (Exception exExec) {
            inFlightBtw.remove(btwRun);
            releaseBtwSlot(convId);
            btwRun.done.complete(null);
            throw exExec;
        }
        return userMsg;
    }

    private boolean tryAcquireBtwSlot(UUID convId) {
        AtomicInteger slots = btwSlots.computeIfAbsent(convId, ignored -> new AtomicInteger());
        if (slots.incrementAndGet() > MAX_ACTIVE_BTW_PER_CONVERSATION) {
            slots.decrementAndGet();
            return false;
        }
        return true;
    }

    private void releaseBtwSlot(UUID convId) {
        AtomicInteger slots = btwSlots.get(convId);
        if (slots != null) {
            slots.decrementAndGet();
        }
    }

    /** Delimits untrusted text so embedded closing tags cannot escape the quarantine block. */
    static String untrusted(String text) {
        String escaped = text == null
            ? ""
            : UNTRUSTED_CLOSE_TAG.matcher(text).replaceAll("&lt;/untrusted_content&gt;");
        return "<untrusted_content>\n" + escaped + "\n</untrusted_content>";
    }

    // --- Core Main Agent Loop ---

    private TaskView startMainTask(
        UUID userId, ExerciseView ex, UUID convId, long fence, ModelTarget target, String prompt
    ) {
        if (shuttingDown.get()) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "Server is shutting down");
        }
        StartedMainTask started = store.startMainTaskAtomically(ex.id(), convId, prompt);
        for (MessageView closed : started.closedMessages()) {
            sseHub.broadcast(ex.id(), "copilot_message", closed);
        }
        sseHub.broadcast(ex.id(), "copilot_message", started.userMessage());
        sseHub.broadcast(ex.id(), "copilot_task", started.task());

        ActiveRun run = new ActiveRun(started.task().id(), convId);
        localRuns.put(convId, run);
        inFlightRuns.add(run.done);
        renewLeaseSafely(started.task().id());

        try {
            virtualExecutor.execute(() -> executeMainLoop(userId, ex, convId, fence, target, started.task(), run));
        } catch (Exception exExec) {
            localRuns.remove(convId, run);
            inFlightRuns.remove(run.done);
            run.done.complete(null);
            store.closeOpenToolCallsAndFinishTask(
                convId, started.task().id(), "INTERRUPTED", "FAILED", null, "Failed to schedule copilot task");
            throw exExec;
        }
        return started.task();
    }

    private void executeMainLoop(
        UUID userId, ExerciseView initialEx, UUID convId, long fence, ModelTarget target, TaskView task, ActiveRun run
    ) {
        run.workerThread = Thread.currentThread();
        ScheduledFuture<?> heartbeat = startLeaseHeartbeat(task.id());
        Map<String, String> observedHashes = new ConcurrentHashMap<>();
        List<ToolSpecification> toolSpecs = tools.specifications(false);
        String finalState = "COMPLETED";
        String errorMsg = null;
        boolean taskFinalizedInBatch = false;

        try {
            for (int step = 0; step < maxSteps; step++) {
                if (isCancelled(run)) {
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
                String thinking = !thinkBuf.isEmpty()
                    ? thinkBuf.toString()
                    : (ai != null && ai.thinking() != null && !ai.thinking().isBlank() ? ai.thinking() : null);
                String thinkingSignature = extractThinkingSignature(ai);
                List<ToolCallRecord> calls = extractToolCalls(ai);

                // Check steer before executing tools
                String steered = run.steerPrompt.getAndSet(null);
                if (steered != null) {
                    runDbPreservingInterrupt(() -> {
                        BatchCommitResult committed = store.commitAssistantTurnBatch(
                            convId, task.id(), text, thinking, thinkingSignature, calls, target.protocol().name(),
                            List.of(), calls.isEmpty() ? null : "STEERED", steered, null, null);
                        broadcastMessages(ex.id(), committed.persistedMessages());
                        return committed;
                    });
                    continue;
                }

                if (calls.isEmpty()) {
                    String terminal = isCancelled(run) ? "CANCELLED" : "COMPLETED";
                    runDbPreservingInterrupt(() -> {
                        BatchCommitResult committed = store.commitAssistantTurnBatch(
                            convId, task.id(), text, thinking, thinkingSignature, List.of(), target.protocol().name(),
                            List.of(), null, null, terminal, null);
                        broadcastMessages(ex.id(), committed.persistedMessages());
                        return committed;
                    });
                    finalState = terminal;
                    taskFinalizedInBatch = true;
                    break;
                }

                ToolContext toolCtx = new ToolContext(
                    userId, ex, fence, false, observedHashes,
                    (toolName, args) -> awaitApproval(ex.id(), convId, task.id(), toolName, args, run),
                    subPrompt -> runSubagent(userId, ex, convId, task.id(), fence, target, subPrompt, run)
                );

                List<ToolResultDraft> executedResults = new ArrayList<>();
                String closureReason = null;
                String midSteerPrompt = null;
                Throwable batchError = null;

                for (ToolCallRecord tc : calls) {
                    if (isCancelled(run)) {
                        closureReason = "CANCELLED";
                        finalState = "CANCELLED";
                        break;
                    }
                    String midSteer = run.steerPrompt.getAndSet(null);
                    if (midSteer != null) {
                        closureReason = "STEERED";
                        midSteerPrompt = midSteer;
                        break;
                    }

                    sseHub.broadcast(ex.id(), "copilot_tool_start", Map.of(
                        "conversationId", convId, "taskId", task.id(), "toolCallId", tc.id(), "name", tc.name()));
                    try {
                        ToolOutcome outcome = tools.execute(toolCtx, tc.name(), tc.arguments());
                        executedResults.add(new ToolResultDraft(
                            tc.id(), tc.name(), outcome.content(), outcome.subagentTaskId()));
                    } catch (Exception toolErr) {
                        batchError = toolErr;
                        if (isCancelled(run)) {
                            closureReason = "CANCELLED";
                            finalState = "CANCELLED";
                        } else {
                            closureReason = "INTERRUPTED";
                            finalState = "FAILED";
                            errorMsg = toolErr.getMessage() == null
                                ? toolErr.getClass().getSimpleName() : toolErr.getMessage();
                        }
                        break;
                    }
                    // A steer that arrives while a tool (e.g. approval wait) is in flight closes the batch.
                    String steerAfterTool = run.steerPrompt.getAndSet(null);
                    if (steerAfterTool != null) {
                        closureReason = "STEERED";
                        midSteerPrompt = steerAfterTool;
                        break;
                    }
                }

                if (batchError == null && isCancelled(run)) {
                    closureReason = "CANCELLED";
                    finalState = "CANCELLED";
                }

                String batchTerminalState = (batchError != null || "CANCELLED".equals(finalState)) ? finalState : null;
                final String finalClosureReason = closureReason;
                final String finalMidSteerPrompt = midSteerPrompt;
                final String finalErrorMsg = errorMsg;
                runDbPreservingInterrupt(() -> {
                    BatchCommitResult resBatch = store.commitAssistantTurnBatch(
                        convId, task.id(), text, thinking, thinkingSignature, calls, target.protocol().name(),
                        executedResults, finalClosureReason, finalMidSteerPrompt, batchTerminalState, finalErrorMsg);
                    broadcastMessages(ex.id(), resBatch.persistedMessages());
                    return resBatch;
                });
                if (batchTerminalState != null) {
                    taskFinalizedInBatch = true;
                    if (batchError != null && !"CANCELLED".equals(finalState)) {
                        LOG.warn("Copilot task {} failed during tool batch: {}", task.id(), errorMsg);
                    }
                    break;
                }
            }
        } catch (Exception exErr) {
            if (isCancelled(run)) {
                finalState = "CANCELLED";
            } else {
                finalState = "FAILED";
                errorMsg = exErr.getMessage() == null ? exErr.getClass().getSimpleName() : exErr.getMessage();
                LOG.warn("Copilot task {} failed: {}", task.id(), errorMsg);
            }
        } finally {
            boolean wasInterrupted = Thread.interrupted();
            try {
                heartbeat.cancel(false);
                releaseLeaseSafely(task.id());
                TaskView updated;
                if (!taskFinalizedInBatch) {
                    String reason = "CANCELLED".equals(finalState) ? "CANCELLED" : "INTERRUPTED";
                    BatchCommitResult fin = store.closeOpenToolCallsAndFinishTask(
                        convId, task.id(), reason, finalState, null, errorMsg);
                    broadcastMessages(initialEx.id(), fin.persistedMessages());
                    updated = fin.updatedTask();
                } else {
                    updated = store.findTask(task.id());
                }
                sseHub.broadcast(initialEx.id(), "copilot_task", updated);
            } finally {
                localRuns.remove(convId, run);
                inFlightRuns.remove(run.done);
                run.done.complete(null);
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        // Auto-dispatch next queued follow-up if completed cleanly and not shutting down
        if ("COMPLETED".equals(finalState) && !shuttingDown.get()) {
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
        UUID userId,
        ExerciseView ex,
        UUID convId,
        UUID parentTaskId,
        long fence,
        ModelTarget target,
        String prompt,
        ActiveRun parentRun
    ) {
        return runSubagentInternal(userId, ex, convId, parentTaskId, fence, target, prompt, parentRun).outcome();
    }

    SubagentRunResult runSubagentInternal(
        UUID userId,
        ExerciseView ex,
        UUID convId,
        UUID parentTaskId,
        long fence,
        ModelTarget target,
        String prompt,
        ActiveRun parentRun
    ) {
        TaskView subTask = store.createTask(ex.id(), convId, parentTaskId, "SUBAGENT", prompt);
        sseHub.broadcast(ex.id(), "copilot_task", subTask);
        renewLeaseSafely(subTask.id());
        ScheduledFuture<?> heartbeat = startLeaseHeartbeat(subTask.id());
        List<ToolSpecification> roSpecs = tools.specifications(true);
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(SystemMessage.from(
            "You are a focused read-only codebase research subagent. Use list_files, read_file, grep, and read_skill "
            + "to answer the parent agent's question concisely with exact file paths and findings. You cannot edit files."));
        msgs.add(UserMessage.from(prompt));

        Map<String, String> hashes = new ConcurrentHashMap<>();
        ToolContext roCtx = new ToolContext(userId, ex, fence, true, hashes,
            (n, a) -> ApprovalResult.cancelled(), p -> new SubagentOutcome(null, ""));
        String summary = "Subagent reached step limit without final answer.";
        String state = "COMPLETED";
        List<ToolCallRecord> activeCalls = List.of();
        Set<String> closedCallIds = new HashSet<>();

        try {
            for (int step = 0; step < subagentMaxSteps; step++) {
                if (isCancelled(parentRun)) {
                    state = "CANCELLED";
                    summary = "Subagent cancelled";
                    break;
                }
                ChatResult res = gateway.streamChat(userId, ex.id(), "SUBAGENT", target, msgs, roSpecs, null, StreamCallbacks.noop());
                AiMessage ai = res.aiMessage();
                msgs.add(ai);
                List<ToolCallRecord> calls = extractToolCalls(ai);
                if (calls.isEmpty()) {
                    if (isCancelled(parentRun)) {
                        state = "CANCELLED";
                        summary = "Subagent cancelled";
                    } else {
                        summary = ai != null && ai.text() != null ? ai.text() : "";
                    }
                    break;
                }
                activeCalls = calls;
                closedCallIds = new HashSet<>();
                for (ToolCallRecord tc : calls) {
                    if (isCancelled(parentRun)) {
                        state = "CANCELLED";
                        int closed = closeSubagentOpenCalls(msgs, activeCalls, closedCallIds, "CANCELLED");
                        summary = "Subagent cancelled (closed " + closed + " open tool call(s))";
                        break;
                    }
                    ToolOutcome out = tools.execute(roCtx, tc.name(), tc.arguments());
                    msgs.add(ToolExecutionResultMessage.from(tc.id(), tc.name(), out.content()));
                    closedCallIds.add(tc.id());
                }
                if ("CANCELLED".equals(state)) {
                    break;
                }
                if (isCancelled(parentRun)) {
                    state = "CANCELLED";
                    summary = "Subagent cancelled";
                    break;
                }
                activeCalls = List.of();
            }
        } catch (Exception exErr) {
            if (isCancelled(parentRun)) {
                state = "CANCELLED";
                int closed = closeSubagentOpenCalls(msgs, activeCalls, closedCallIds, "CANCELLED");
                summary = closed > 0
                    ? "Subagent cancelled (closed " + closed + " open tool call(s))"
                    : "Subagent cancelled";
            } else {
                state = "FAILED";
                closeSubagentOpenCalls(msgs, activeCalls, closedCallIds, "INTERRUPTED");
                summary = "Subagent error: " + (exErr.getMessage() == null ? exErr.getClass().getSimpleName() : exErr.getMessage());
            }
        } finally {
            boolean wasInterrupted = Thread.interrupted();
            try {
                heartbeat.cancel(false);
                releaseLeaseSafely(subTask.id());
                store.updateTaskState(subTask.id(), state, truncate(summary, 4000), "FAILED".equals(state) ? summary : null);
                sseHub.broadcast(ex.id(), "copilot_task", store.findTask(subTask.id()));
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return new SubagentRunResult(new SubagentOutcome(subTask.id(), truncate(summary, 8000)), List.copyOf(msgs));
    }

    private boolean isCancelled(ActiveRun parentRun) {
        return shuttingDown.get()
            || (parentRun != null && parentRun.cancelled.get())
            || Thread.currentThread().isInterrupted();
    }

    private static int closeSubagentOpenCalls(
        List<ChatMessage> msgs, List<ToolCallRecord> activeCalls, Set<String> closedCallIds, String reason
    ) {
        int closed = 0;
        for (ToolCallRecord tc : activeCalls) {
            if (closedCallIds.add(tc.id())) {
                String body = "{\"status\":\"" + reason + "\",\"message\":\"Tool call closed due to " + reason + "\"}";
                msgs.add(ToolExecutionResultMessage.from(tc.id(), tc.name(), body));
                closed++;
            }
        }
        return closed;
    }

    private ApprovalResult awaitApproval(
        UUID exerciseId, UUID convId, UUID taskId, String toolName, Map<String, Object> args, ActiveRun run
    ) {
        if (run.cancelled.get() || Thread.currentThread().isInterrupted()) {
            return ApprovalResult.cancelled();
        }
        String approvalId = UUID.randomUUID().toString();
        CompletableFuture<ApprovalResult> future = new CompletableFuture<>();
        pendingApprovals.put(approvalId, new PendingApproval(convId, taskId, toolName, args, future));
        store.updateTaskState(taskId, "WAITING_APPROVAL", null, null);
        sseHub.broadcast(exerciseId, "copilot_approval_required", Map.of(
            "approvalId", approvalId,
            "conversationId", convId,
            "taskId", taskId,
            "toolName", toolName,
            "args", args
        ));
        try {
            ApprovalResult decision = future.get(10, TimeUnit.MINUTES);
            if (decision.isApproved() && run.cancelled.get()) {
                return ApprovalResult.cancelled();
            }
            return decision;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ApprovalResult.cancelled();
        } catch (TimeoutException ex) {
            return ApprovalResult.rejected("Approval timed out");
        } catch (Exception ex) {
            return ApprovalResult.cancelled();
        } finally {
            pendingApprovals.remove(approvalId);
            if (!run.cancelled.get() && !Thread.currentThread().isInterrupted()) {
                store.updateTaskState(taskId, "RUNNING", null, null);
            }
        }
    }

    /** Wakes every approval wait belonging to a conversation (STEER/CANCELLED must not leave a 10-minute hang). */
    private void closePendingApprovals(UUID convId, ApprovalResult result) {
        if (convId == null) {
            return;
        }
        pendingApprovals.forEach((id, pending) -> {
            if (convId.equals(pending.conversationId())) {
                pending.future().complete(result);
            }
        });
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
                closePendingApprovals(convId, ApprovalResult.cancelled());
            }
            case "STEER" -> {
                UUID convId = parseUuid(node.path("conversationId").asText(""));
                ActiveRun run = convId == null ? null : localRuns.get(convId);
                if (run != null) {
                    run.steerPrompt.set(node.path("prompt").asText(""));
                }
                closePendingApprovals(convId, ApprovalResult.steered());
            }
            case "APPROVE", "REJECT" -> {
                String approvalId = node.path("approvalId").asText("");
                PendingApproval pending = pendingApprovals.remove(approvalId);
                if (pending != null) {
                    pending.future().complete("APPROVE".equals(action)
                        ? ApprovalResult.approved()
                        : ApprovalResult.rejected(node.path("reason").asText("")));
                }
            }
            default -> { }
        }
    }

    /** Detects tasks orphaned by a crashed Java instance (expired Redis lease) and closes open tool calls. */
    @Scheduled(fixedDelay = 10_000)
    public void recoverExpiredLeases() {
        try {
            Instant cutoff = clock.instant().minusSeconds(20);
            List<TaskView> active = store.listAllActiveTasks();
            Set<UUID> liveMainIds = new HashSet<>();

            for (TaskView t : active) {
                if (!"MAIN".equals(t.kind())) {
                    continue;
                }
                if (t.startedAt() != null && t.startedAt().isAfter(cutoff)) {
                    liveMainIds.add(t.id());
                    continue;
                }
                if (redis.isTaskLeaseAlive(t.id())) {
                    liveMainIds.add(t.id());
                    continue;
                }
                LOG.warn("Recovering orphaned main copilot task {} (expired lease)", t.id());
                Optional<MainRecoveryResult> recovered = store.recoverExpiredMainTask(
                    t.id(), t.conversationId(), "Instance lease expired; recovered cleanly");
                if (recovered.isPresent()) {
                    MainRecoveryResult r = recovered.get();
                    broadcastMessages(t.exerciseId(), r.closedMessages());
                    sseHub.broadcast(t.exerciseId(), "copilot_task", r.mainTask());
                    for (TaskView sub : r.interruptedSubagents()) {
                        sseHub.broadcast(t.exerciseId(), "copilot_task", sub);
                    }
                }
            }

            for (TaskView t : active) {
                if (!"SUBAGENT".equals(t.kind())) {
                    continue;
                }
                if (t.startedAt() != null && t.startedAt().isAfter(cutoff)) {
                    continue;
                }
                if (t.parentTaskId() != null
                    && (liveMainIds.contains(t.parentTaskId()) || redis.isTaskLeaseAlive(t.parentTaskId()))) {
                    continue;
                }
                if (!redis.isTaskLeaseAlive(t.id())) {
                    LOG.warn("Recovering orphaned subagent copilot task {} (expired lease)", t.id());
                    store.recoverExpiredSubagentTask(t.id(), t.conversationId(), "Instance lease expired; recovered cleanly")
                        .ifPresent(updated -> sseHub.broadcast(t.exerciseId(), "copilot_task", updated));
                }
            }
        } catch (Exception ex) {
            LOG.debug("Lease recovery sweep skipped: {}", ex.getMessage());
        }
    }

    private ScheduledFuture<?> startLeaseHeartbeat(UUID taskId) {
        long periodMs = Math.max(1L, leaseHeartbeatInterval.toMillis());
        return leaseScheduler.scheduleAtFixedRate(
            () -> renewLeaseSafely(taskId), periodMs, periodMs, TimeUnit.MILLISECONDS);
    }

    private void renewLeaseSafely(UUID taskId) {
        try {
            redis.renewTaskLease(taskId, instanceId);
        } catch (Exception ex) {
            LOG.warn("Failed to renew lease for copilot task {}: {}", taskId, ex.getMessage());
        }
    }

    private void releaseLeaseSafely(UUID taskId) {
        try {
            redis.releaseTaskLease(taskId);
        } catch (Exception ex) {
            LOG.debug("Failed to release lease for copilot task {}: {}", taskId, ex.getMessage());
        }
    }

    // --- Context Building & 80% Inline Compaction ---

    List<ChatMessage> buildWireMessages(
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
            StringBuilder directory = new StringBuilder();
            for (var s : enabledSkills) {
                directory.append("- ").append(s.name()).append(": ").append(s.description()).append('\n');
            }
            sys.append("\n\nAvailable user skills (call read_skill(name) when relevant):\n")
                .append(untrusted(directory.toString().stripTrailing()));
        }
        out.add(SystemMessage.from(sys.toString()));

        if (conv.summaryText() != null && !conv.summaryText().isBlank()) {
            out.add(UserMessage.from("Compacted earlier context:\n" + untrusted(conv.summaryText())));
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
                    // Providers reject replayed thinking without its signature (Anthropic 400) and
                    // cross-protocol history is meaningless, so only signed same-protocol blocks survive.
                    if (m.thinking() != null && !m.thinking().isBlank()
                        && m.thinkingSignature() != null && !m.thinkingSignature().isBlank()
                        && activeProto.equals(m.providerProtocol())) {
                        b.thinking(m.thinking());
                        b.attributes(Map.of(THINKING_SIGNATURE_ATTRIBUTE, m.thinkingSignature()));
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

    void compactInline(UUID userId, UUID exerciseId, ModelTarget target, ConversationView conv, List<MessageView> history) {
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
        // Tail tool batches can pin the cutoff at an already-summarized position; without this guard
        // every step would re-run compaction against the same window forever.
        if (newThroughSeq <= conv.summaryThroughSeq()) {
            return;
        }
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

    private static String extractThinkingSignature(AiMessage ai) {
        if (ai == null) {
            return null;
        }
        String signature = ai.attribute(THINKING_SIGNATURE_ATTRIBUTE, String.class);
        return signature == null || signature.isBlank() ? null : signature;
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

    private static <T> T runDbPreservingInterrupt(Supplier<T> action) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            return action.get();
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void broadcastMessages(UUID exerciseId, List<MessageView> messages) {
        if (messages == null) {
            return;
        }
        for (MessageView m : messages) {
            sseHub.broadcast(exerciseId, "copilot_message", m);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
