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
            SELECT id, conversation_id, seq, role, content, thinking, tool_calls_json,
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
        int nextSeq = nextSeq(convId);
        UUID id = UUID.randomUUID();
        String tcJson = (toolCalls == null || toolCalls.isEmpty()) ? null : AppConfig.toJson(mapper, toolCalls);
        jdbc.sql("""
            INSERT INTO copilot_messages
              (id, conversation_id, seq, role, content, thinking, tool_calls_json,
               tool_call_id, tool_name, provider_protocol, subagent_task_id)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
            """)
            .params(id, convId, nextSeq, role, content == null ? "" : content, thinking,
                tcJson, toolCallId, toolName, providerProtocol, subagentTaskId)
            .update();
        jdbc.sql("UPDATE copilot_conversations SET updated_at = now() WHERE id = ?").param(convId).update();
        return findMessage(id);
    }

    /**
     * Atomically closes any dangling tool_calls on the latest ASSISTANT message with synthetic TOOL results
     * (CANCELLED / STEERED / INTERRUPTED) so the provider never rejects the next turn for unclosed tool calls.
     */
    @Transactional
    public List<MessageView> closeOpenToolCalls(UUID convId, String reason) {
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
        List<MessageView> added = new ArrayList<>();
        for (ToolCallRecord tc : msgs.get(lastAssistantIdx).toolCalls()) {
            if (!closedIds.contains(tc.id())) {
                String body = "{\"status\":\"" + reason + "\",\"message\":\"Tool call closed due to " + reason + "\"}";
                added.add(appendMessage(convId, "TOOL", body, null, null, tc.id(), tc.name(), null, null));
            }
        }
        return added;
    }

    private int nextSeq(UUID convId) {
        Integer max = jdbc.sql("SELECT coalesce(max(seq), 0) FROM copilot_messages WHERE conversation_id = ?")
            .param(convId).query(Integer.class).single();
        return (max == null ? 0 : max) + 1;
    }

    private MessageView findMessage(UUID id) {
        return jdbc.sql("""
            SELECT id, conversation_id, seq, role, content, thinking, tool_calls_json,
                   tool_call_id, tool_name, provider_protocol, subagent_task_id, created_at
            FROM copilot_messages WHERE id = ?
            """)
            .param(id).query(this::mapMessage).single();
    }

    // --- Tasks ---

    public TaskView createTask(UUID exerciseId, UUID convId, UUID parentTaskId, String kind, String prompt) {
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
        boolean terminal = !"RUNNING".equals(state) && !"WAITING_APPROVAL".equals(state);
        if (terminal) {
            jdbc.sql("""
                UPDATE copilot_tasks
                SET state = ?, result_summary = coalesce(?, result_summary),
                    error_message = coalesce(?, error_message), finished_at = now()
                WHERE id = ?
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

    public List<TaskView> listAllActiveTasks() {
        return jdbc.sql("""
            SELECT id, exercise_id, conversation_id, parent_task_id, kind, state, prompt,
                   result_summary, error_message, started_at, finished_at
            FROM copilot_tasks WHERE state IN ('RUNNING', 'WAITING_APPROVAL')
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
        return jdbc.sql("""
            SELECT id, conversation_id, role, content, thinking, created_at
            FROM copilot_btw_messages WHERE conversation_id = ? ORDER BY created_at ASC LIMIT 60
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
            toInstant(rs.getTimestamp("created_at"))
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
