package ai.codecraft.copilot;

import ai.codecraft.common.AppConfig;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.copilot.CopilotDtos.BtwMessageView;
import ai.codecraft.copilot.CopilotDtos.ConversationView;
import ai.codecraft.copilot.CopilotDtos.FollowupView;
import ai.codecraft.copilot.CopilotDtos.MessageView;
import ai.codecraft.copilot.CopilotDtos.TaskView;
import ai.codecraft.copilot.CopilotDtos.ToolCallRecord;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistence layer for Copilot conversations, tasks, messages, follow-ups, and BTW side-questions.
 * Enforces strict atomic tool_calls <-> tool_result closure across cancellations, steers, and crashes.
 */
@Repository
public class CopilotStore {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public record StartedMainTask(TaskView task, MessageView userMessage, List<MessageView> closedMessages) {}

    public record ToolResultDraft(String toolCallId, String toolName, String content, UUID subagentTaskId) {}

    public record BatchCommitResult(List<MessageView> persistedMessages, TaskView updatedTask) {}

    public record MainRecoveryResult(List<MessageView> closedMessages, TaskView mainTask, List<TaskView> interruptedSubagents) {}

    public CopilotStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<ConversationView> listConversations(UUID exerciseId) {
        return jdbc.sql("""
            SELECT id, exercise_id, title, summary_text, summary_through_seq, created_at, updated_at
            FROM copilot_conversations WHERE exercise_id = ? ORDER BY created_at ASC
            """)
            .param(exerciseId)
            .query(this::mapConversation)
            .list();
    }

    public ConversationView getOrCreateDefault(UUID exerciseId) {
        List<ConversationView> existing = listConversations(exerciseId);
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        return createConversation(exerciseId, "Default");
    }

    public ConversationView createConversation(UUID exerciseId, String title) {
        UUID id = UUID.randomUUID();
        String cleanTitle = title == null || title.isBlank() ? "Chat" : title.trim();
        jdbc.sql("INSERT INTO copilot_conversations (id, exercise_id, title) VALUES (?, ?, ?)")
            .params(id, exerciseId, cleanTitle.length() > 80 ? cleanTitle.substring(0, 80) : cleanTitle)
            .update();
        return requireConversation(exerciseId, id);
    }

    public ConversationView requireConversation(UUID exerciseId, UUID convId) {
        return jdbc.sql("""
            SELECT id, exercise_id, title, summary_text, summary_through_seq, created_at, updated_at
            FROM copilot_conversations WHERE id = ? AND exercise_id = ?
            """)
            .params(convId, exerciseId)
            .query(this::mapConversation)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Copilot conversation not found"));
    }

    public void updateSummary(UUID convId, String summaryText, int throughSeq) {
        jdbc.sql("UPDATE copilot_conversations SET summary_text = ?, summary_through_seq = ?, updated_at = now() WHERE id = ?")
            .params(summaryText, throughSeq, convId)
            .update();
    }

    // --- Messages ---

    public List<MessageView> listMessages(UUID convId) {
        return jdbc.sql("""
            SELECT id, conversation_id, seq, role, content, thinking, thinking_signature, tool_calls_json,
                   tool_call_id, tool_name, provider_protocol, subagent_task_id, created_at
            FROM copilot_messages WHERE conversation_id = ? ORDER BY seq ASC
            """)
            .param(convId)
            .query(this::mapMessage)
            .list();
    }

    @Transactional
    public MessageView appendMessage(
        UUID convId,
        String role,
        String content,
        String thinking,
        List<ToolCallRecord> toolCalls,
        String toolCallId,
        String toolName,
        String providerProtocol,
        UUID subagentTaskId
    ) {
        lockConversation(convId);
        int seq = nextSeqUnlocked(convId);
        MessageView msg = appendMessageInTx(
            convId, seq, role, content, thinking, null, toolCalls, toolCallId, toolName, providerProtocol, subagentTaskId);
        touchConversation(convId);
        return msg;
    }

    /**
     * Atomically closes any dangling tool_calls on the latest ASSISTANT message with synthetic TOOL results
     * (CANCELLED / STEERED / INTERRUPTED) so the provider never rejects the next turn for unclosed tool calls.
     */
    @Transactional
    public List<MessageView> closeOpenToolCalls(UUID convId, String reason) {
        lockConversation(convId);
        List<MessageView> added = closeOpenToolCallsInTx(convId, reason);
        if (!added.isEmpty()) {
            touchConversation(convId);
        }
        return added;
    }

    /**
     * Atomically locks the conversation row, verifies no MAIN task is active, closes any dangling tool_calls,
     * appends the USER prompt message, and creates the new MAIN task in a single transaction.
     */
    @Transactional
    public StartedMainTask startMainTaskAtomically(UUID exerciseId, UUID convId, String prompt) {
        lockConversation(convId);
        if (findActiveMainTask(convId).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Copilot task already running; use steer or follow-up");
        }
        List<MessageView> closed = closeOpenToolCallsInTx(convId, "INTERRUPTED");
        int seq = nextSeqUnlocked(convId);
        MessageView userMsg = appendMessageInTx(
            convId, seq, "USER", prompt, null, null, null, null, null, null, null);
        touchConversation(convId);
        TaskView task = createTaskInTx(exerciseId, convId, null, "MAIN", prompt);
        return new StartedMainTask(task, userMsg, closed);
    }

    /**
     * Atomically persists an ASSISTANT turn (with optional tool_calls), its executed TOOL results,
     * any synthetic closure TOOL results (CANCELLED / STEERED / INTERRUPTED), optional steer USER message,
     * and optional terminal task state transition in a single transaction under a conversation row lock.
     */
    @Transactional
    public BatchCommitResult commitAssistantTurnBatch(
        UUID convId,
        UUID taskId,
        String assistantContent,
        String assistantThinking,
        String assistantThinkingSignature,
        List<ToolCallRecord> toolCalls,
        String providerProtocol,
        List<ToolResultDraft> executedToolResults,
        String closureReason,
        String steerPrompt,
        String terminalState,
        String errorMessage
    ) {
        lockConversation(convId);
        int seq = nextSeqUnlocked(convId);
        List<MessageView> persisted = new ArrayList<>();
        persisted.add(appendMessageInTx(
            convId, seq++, "ASSISTANT", assistantContent, assistantThinking, assistantThinkingSignature,
            toolCalls, null, null, providerProtocol, null));

        Set<String> closedIds = new HashSet<>();
        if (executedToolResults != null) {
            for (ToolResultDraft tr : executedToolResults) {
                persisted.add(appendMessageInTx(
                    convId, seq++, "TOOL", tr.content(), null, null, null,
                    tr.toolCallId(), tr.toolName(), null, tr.subagentTaskId()));
                if (tr.toolCallId() != null) {
                    closedIds.add(tr.toolCallId());
                }
            }
        }
        if (closureReason != null && toolCalls != null && !toolCalls.isEmpty()) {
            String body = closureBody(closureReason);
            for (ToolCallRecord tc : toolCalls) {
                if (!closedIds.contains(tc.id())) {
                    persisted.add(appendMessageInTx(
                        convId, seq++, "TOOL", body, null, null, null, tc.id(), tc.name(), null, null));
                }
            }
        }
        if (steerPrompt != null && !steerPrompt.isBlank()) {
            persisted.add(appendMessageInTx(
                convId, seq++, "USER", steerPrompt, null, null, null, null, null, null, null));
        }
        touchConversation(convId);

        TaskView updatedTask = null;
        if (terminalState != null) {
            updateTaskStateInTx(taskId, terminalState, null, errorMessage);
            updatedTask = findTask(taskId);
        }
        return new BatchCommitResult(persisted, updatedTask);
    }

    /**
     * Atomically closes any open tool_calls on the conversation and transitions the task state.
     */
    @Transactional
    public BatchCommitResult closeOpenToolCallsAndFinishTask(
        UUID convId,
        UUID taskId,
        String closureReason,
        String terminalState,
        String summary,
        String errorMessage
    ) {
        lockConversation(convId);
        List<MessageView> closed = closureReason == null ? List.of() : closeOpenToolCallsInTx(convId, closureReason);
        if (!closed.isEmpty()) {
            touchConversation(convId);
        }
        updateTaskStateInTx(taskId, terminalState, summary, errorMessage);
        return new BatchCommitResult(closed, findTask(taskId));
    }

    /**
     * Atomically recovers an expired MAIN task: closes parent open tool_calls once, marks the MAIN task INTERRUPTED,
     * and marks any still-active child SUBAGENT tasks INTERRUPTED without double-closing parent messages.
     */
    @Transactional
    public Optional<MainRecoveryResult> recoverExpiredMainTask(UUID taskId, UUID convId, String errorMessage) {
        lockConversation(convId);
        TaskView current = findTask(taskId);
        if (!isTaskActive(current.state())) {
            return Optional.empty();
        }
        List<MessageView> closed = closeOpenToolCallsInTx(convId, "INTERRUPTED");
        if (!closed.isEmpty()) {
            touchConversation(convId);
        }
        updateTaskStateInTx(taskId, "INTERRUPTED", null, errorMessage);

        List<UUID> activeChildIds = jdbc.sql("""
            SELECT id FROM copilot_tasks
            WHERE parent_task_id = ? AND kind = 'SUBAGENT' AND state IN ('RUNNING', 'WAITING_APPROVAL')
            """)
            .param(taskId)
            .query((rs, row) -> UUID.fromString(rs.getString("id")))
            .list();
        List<TaskView> updatedSubs = new ArrayList<>();
        for (UUID childId : activeChildIds) {
            updateTaskStateInTx(childId, "INTERRUPTED", null, errorMessage);
            updatedSubs.add(findTask(childId));
        }
        return Optional.of(new MainRecoveryResult(closed, findTask(taskId), updatedSubs));
    }

    /**
     * Atomically marks an orphaned SUBAGENT task INTERRUPTED without modifying the parent conversation's messages.
     */
    @Transactional
    public Optional<TaskView> recoverExpiredSubagentTask(UUID taskId, UUID convId, String errorMessage) {
        lockConversation(convId);
        TaskView current = findTask(taskId);
        if (!isTaskActive(current.state())) {
            return Optional.empty();
        }
        updateTaskStateInTx(taskId, "INTERRUPTED", null, errorMessage);
        return Optional.of(findTask(taskId));
    }

    private static boolean isTaskActive(String state) {
        return "RUNNING".equals(state) || "WAITING_APPROVAL".equals(state);
    }

    private void lockConversation(UUID convId) {
        jdbc.sql("SELECT id FROM copilot_conversations WHERE id = ? FOR UPDATE")
            .param(convId)
            .query((rs, row) -> rs.getString("id"))
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Copilot conversation not found"));
    }

    private void touchConversation(UUID convId) {
        jdbc.sql("UPDATE copilot_conversations SET updated_at = now() WHERE id = ?").param(convId).update();
    }

    private MessageView appendMessageInTx(
        UUID convId,
        int seq,
        String role,
        String content,
        String thinking,
        String thinkingSignature,
        List<ToolCallRecord> toolCalls,
        String toolCallId,
        String toolName,
        String providerProtocol,
        UUID subagentTaskId
    ) {
        UUID id = UUID.randomUUID();
        String tcJson = (toolCalls == null || toolCalls.isEmpty()) ? null : AppConfig.toJson(mapper, toolCalls);
        jdbc.sql("""
            INSERT INTO copilot_messages
              (id, conversation_id, seq, role, content, thinking, thinking_signature, tool_calls_json,
               tool_call_id, tool_name, provider_protocol, subagent_task_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
            """)
            .params(id, convId, seq, role, content == null ? "" : content, thinking, thinkingSignature,
                tcJson, toolCallId, toolName, providerProtocol, subagentTaskId)
            .update();
        return findMessage(id);
    }

    private List<MessageView> closeOpenToolCallsInTx(UUID convId, String reason) {
        List<MessageView> msgs = listMessages(convId);
        if (msgs.isEmpty()) {
            return List.of();
        }
        int lastAssistantIdx = -1;
        for (int i = msgs.size() - 1; i >= 0; i--) {
            MessageView m = msgs.get(i);
            if ("ASSISTANT".equals(m.role()) && m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                lastAssistantIdx = i;
                break;
            }
            if (!"TOOL".equals(m.role())) {
                break;
            }
        }
        if (lastAssistantIdx < 0) {
            return List.of();
        }
        Set<String> closedIds = new HashSet<>();
        for (int i = lastAssistantIdx + 1; i < msgs.size(); i++) {
            MessageView m = msgs.get(i);
            if ("TOOL".equals(m.role()) && m.toolCallId() != null) {
                closedIds.add(m.toolCallId());
            }
        }
        int seq = nextSeqUnlocked(convId);
        List<MessageView> added = new ArrayList<>();
        for (ToolCallRecord tc : msgs.get(lastAssistantIdx).toolCalls()) {
            if (!closedIds.contains(tc.id())) {
                String body = closureBody(reason);
                added.add(appendMessageInTx(convId, seq++, "TOOL", body, null, null, null, tc.id(), tc.name(), null, null));
            }
        }
        return added;
    }

    private String closureBody(String reason) {
        return AppConfig.toJson(mapper, Map.of(
            "status", reason,
            "message", "Tool call closed due to " + reason));
    }

    private int nextSeqUnlocked(UUID convId) {
        Integer max = jdbc.sql("SELECT coalesce(max(seq), 0) FROM copilot_messages WHERE conversation_id = ?")
            .param(convId).query(Integer.class).single();
        return (max == null ? 0 : max) + 1;
    }

    private MessageView findMessage(UUID id) {
        return jdbc.sql("""
            SELECT id, conversation_id, seq, role, content, thinking, thinking_signature, tool_calls_json,
                   tool_call_id, tool_name, provider_protocol, subagent_task_id, created_at
            FROM copilot_messages WHERE id = ?
            """)
            .param(id).query(this::mapMessage).single();
    }

    // --- Tasks ---

    public TaskView createTask(UUID exerciseId, UUID convId, UUID parentTaskId, String kind, String prompt) {
        return createTaskInTx(exerciseId, convId, parentTaskId, kind, prompt);
    }

    private TaskView createTaskInTx(UUID exerciseId, UUID convId, UUID parentTaskId, String kind, String prompt) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO copilot_tasks (id, exercise_id, conversation_id, parent_task_id, kind, state, prompt)
            VALUES (?, ?, ?, ?, ?, 'RUNNING', ?)
            """)
            .params(id, exerciseId, convId, parentTaskId, kind, prompt)
            .update();
        return findTask(id);
    }

    public void updateTaskState(UUID taskId, String state, String summary, String errorMessage) {
        updateTaskStateInTx(taskId, state, summary, errorMessage);
    }

    private void updateTaskStateInTx(UUID taskId, String state, String summary, String errorMessage) {
        boolean terminal = !"RUNNING".equals(state) && !"WAITING_APPROVAL".equals(state);
        if (terminal) {
            jdbc.sql("""
                UPDATE copilot_tasks
                SET state = ?, result_summary = coalesce(?, result_summary),
                    error_message = coalesce(?, error_message), finished_at = now()
                WHERE id = ? AND state IN ('RUNNING', 'WAITING_APPROVAL')
                """)
                .params(state, summary, errorMessage, taskId)
                .update();
        } else {
            jdbc.sql("UPDATE copilot_tasks SET state = ? WHERE id = ?").params(state, taskId).update();
        }
    }

    public TaskView findTask(UUID taskId) {
        return jdbc.sql("""
            SELECT id, exercise_id, conversation_id, parent_task_id, kind, state, prompt,
                   result_summary, error_message, started_at, finished_at
            FROM copilot_tasks WHERE id = ?
            """)
            .param(taskId).query(this::mapTask).single();
    }

    public List<TaskView> listTasks(UUID convId) {
        return jdbc.sql("""
            SELECT id, exercise_id, conversation_id, parent_task_id, kind, state, prompt,
                   result_summary, error_message, started_at, finished_at
            FROM copilot_tasks WHERE conversation_id = ? ORDER BY started_at DESC LIMIT 30
            """)
            .param(convId).query(this::mapTask).list();
    }

    public Optional<TaskView> findActiveMainTask(UUID convId) {
        return jdbc.sql("""
            SELECT id, exercise_id, conversation_id, parent_task_id, kind, state, prompt,
                   result_summary, error_message, started_at, finished_at
            FROM copilot_tasks
            WHERE conversation_id = ? AND kind = 'MAIN' AND state IN ('RUNNING', 'WAITING_APPROVAL')
            ORDER BY started_at DESC LIMIT 1
            """)
            .param(convId).query(this::mapTask).optional();
    }

    public List<TaskView> listActiveMainTasks() {
        return jdbc.sql("""
            SELECT id, exercise_id, conversation_id, parent_task_id, kind, state, prompt,
                   result_summary, error_message, started_at, finished_at
            FROM copilot_tasks WHERE kind = 'MAIN' AND state IN ('RUNNING', 'WAITING_APPROVAL')
            ORDER BY started_at ASC
            """)
            .query(this::mapTask).list();
    }

    public List<TaskView> listAllActiveTasks() {
        return jdbc.sql("""
            SELECT id, exercise_id, conversation_id, parent_task_id, kind, state, prompt,
                   result_summary, error_message, started_at, finished_at
            FROM copilot_tasks WHERE state IN ('RUNNING', 'WAITING_APPROVAL')
            ORDER BY CASE WHEN kind = 'MAIN' THEN 0 ELSE 1 END, started_at ASC
            """)
            .query(this::mapTask).list();
    }

    // --- Follow-ups ---

    public FollowupView enqueueFollowup(UUID convId, String prompt) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO copilot_followups (id, conversation_id, prompt, state) VALUES (?, ?, ?, 'QUEUED')")
            .params(id, convId, prompt.trim())
            .update();
        return jdbc.sql("SELECT id, conversation_id, prompt, state, created_at FROM copilot_followups WHERE id = ?")
            .param(id).query(this::mapFollowup).single();
    }

    public List<FollowupView> listFollowups(UUID convId) {
        return jdbc.sql("""
            SELECT id, conversation_id, prompt, state, created_at
            FROM copilot_followups WHERE conversation_id = ? AND state = 'QUEUED' ORDER BY created_at ASC
            """)
            .param(convId).query(this::mapFollowup).list();
    }

    @Transactional
    public Optional<FollowupView> popNextFollowup(UUID convId) {
        Optional<FollowupView> next = jdbc.sql("""
            SELECT id, conversation_id, prompt, state, created_at
            FROM copilot_followups WHERE conversation_id = ? AND state = 'QUEUED'
            ORDER BY created_at ASC LIMIT 1 FOR UPDATE SKIP LOCKED
            """)
            .param(convId).query(this::mapFollowup).optional();
        next.ifPresent(f -> jdbc.sql("UPDATE copilot_followups SET state = 'DISPATCHED' WHERE id = ?")
            .param(f.id()).update());
        return next;
    }

    public void cancelFollowup(UUID convId, UUID followupId) {
        jdbc.sql("UPDATE copilot_followups SET state = 'CANCELLED' WHERE id = ? AND conversation_id = ? AND state = 'QUEUED'")
            .params(followupId, convId).update();
    }

    // --- BTW ---

    public BtwMessageView appendBtw(UUID exerciseId, UUID convId, String role, String content, String thinking) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO copilot_btw_messages (id, exercise_id, conversation_id, role, content, thinking)
            VALUES (?, ?, ?, ?, ?, ?)
            """)
            .params(id, exerciseId, convId, role, content == null ? "" : content, thinking)
            .update();
        return jdbc.sql("SELECT id, conversation_id, role, content, thinking, created_at FROM copilot_btw_messages WHERE id = ?")
            .param(id).query(this::mapBtw).single();
    }

    public List<BtwMessageView> listBtw(UUID convId) {
        // Take the newest 60 first, then present them chronologically; a plain ASC LIMIT drops new messages.
        return jdbc.sql("""
            SELECT id, conversation_id, role, content, thinking, created_at
            FROM (
                SELECT id, conversation_id, role, content, thinking, created_at
                FROM copilot_btw_messages
                WHERE conversation_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT 60
            ) recent
            ORDER BY created_at ASC, id ASC
            """)
            .param(convId).query(this::mapBtw).list();
    }

    // --- Row Mappers ---

    private ConversationView mapConversation(ResultSet rs, int row) throws SQLException {
        return new ConversationView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("exercise_id")),
            rs.getString("title"),
            rs.getString("summary_text"),
            rs.getInt("summary_through_seq"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private TaskView mapTask(ResultSet rs, int row) throws SQLException {
        return new TaskView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("exercise_id")),
            UUID.fromString(rs.getString("conversation_id")),
            toUuid(rs.getString("parent_task_id")),
            rs.getString("kind"),
            rs.getString("state"),
            rs.getString("prompt"),
            rs.getString("result_summary"),
            rs.getString("error_message"),
            toInstant(rs.getTimestamp("started_at")),
            toInstant(rs.getTimestamp("finished_at"))
        );
    }

    private MessageView mapMessage(ResultSet rs, int row) throws SQLException {
        String rawTc = rs.getString("tool_calls_json");
        List<ToolCallRecord> tcs = List.of();
        if (rawTc != null && !rawTc.isBlank()) {
            try {
                tcs = mapper.readValue(rawTc, new TypeReference<List<ToolCallRecord>>() {});
            } catch (Exception ignored) {
                tcs = List.of();
            }
        }
        return new MessageView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("conversation_id")),
            rs.getInt("seq"),
            rs.getString("role"),
            rs.getString("content"),
            rs.getString("thinking"),
            tcs,
            rs.getString("tool_call_id"),
            rs.getString("tool_name"),
            rs.getString("provider_protocol"),
            toUuid(rs.getString("subagent_task_id")),
            toInstant(rs.getTimestamp("created_at")),
            rs.getString("thinking_signature")
        );
    }

    private FollowupView mapFollowup(ResultSet rs, int row) throws SQLException {
        return new FollowupView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("conversation_id")),
            rs.getString("prompt"),
            rs.getString("state"),
            toInstant(rs.getTimestamp("created_at"))
        );
    }

    private BtwMessageView mapBtw(ResultSet rs, int row) throws SQLException {
        return new BtwMessageView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("conversation_id")),
            rs.getString("role"),
            rs.getString("content"),
            rs.getString("thinking"),
            toInstant(rs.getTimestamp("created_at"))
        );
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static UUID toUuid(String raw) {
        return raw == null || raw.isBlank() ? null : UUID.fromString(raw);
    }
}
