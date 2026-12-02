package ai.codecraft.copilot;

import ai.codecraft.common.AppConfig;
import ai.codecraft.common.AppProperties;
import ai.codecraft.exercise.ExerciseDtos.BatchChangeItem;
import ai.codecraft.exercise.ExerciseDtos.CommandRunView;
import ai.codecraft.exercise.ExerciseDtos.ExerciseView;
import ai.codecraft.exercise.ExerciseDtos.FileContentView;
import ai.codecraft.exercise.ExerciseDtos.FileTreeView;
import ai.codecraft.exercise.ExerciseDtos.TestRunView;
import ai.codecraft.exercise.ExerciseService;
import ai.codecraft.skill.SkillService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * Coding Agent tool definitions and executor:
 * - Enforces Read-Before-Edit (observedSha256) on edit_file / write_file
 * - Enforces approval gate when exercise.approvalMode == ASK
 * - Exposes read-only subset to Subagents, full set to Main agent
 * - Supports progressive Skills via read_skill and optional Tavily web_search
 */
@Component
public class CopilotTools {
    private static final int MAX_TOOL_OUTPUT_CHARS = 24_000;

    private final ExerciseService exercises;
    private final SkillService skills;
    private final HttpClient sharedHttpClient;
    private final ObjectMapper mapper;
    private final String webApiKey;
    private final String webBaseUrl;
    private final Duration webTimeout;

    public CopilotTools(
        ExerciseService exercises,
        SkillService skills,
        HttpClient sharedHttpClient,
        ObjectMapper mapper,
        AppProperties properties
    ) {
        this.exercises = exercises;
        this.skills = skills;
        this.sharedHttpClient = sharedHttpClient;
        this.mapper = mapper;
        var cop = properties.copilot();
        this.webApiKey = cop != null && cop.webApiKey() != null ? cop.webApiKey().trim() : "";
        this.webBaseUrl = cop != null && cop.webBaseUrl() != null && !cop.webBaseUrl().isBlank()
            ? cop.webBaseUrl().replaceAll("/+$", "")
            : "https://api.tavily.com";
        this.webTimeout = cop != null && cop.webTimeout() != null ? cop.webTimeout() : Duration.ofSeconds(20);
    }

    public enum ApprovalStatus { APPROVED, REJECTED, CANCELLED, STEERED }

    /** Outcome of an ASK-mode approval wait; carries the user's rejection reason back to the model. */
    public record ApprovalResult(ApprovalStatus status, String reason) {
        public static ApprovalResult approved() {
            return new ApprovalResult(ApprovalStatus.APPROVED, null);
        }

        public static ApprovalResult rejected(String reason) {
            return new ApprovalResult(ApprovalStatus.REJECTED, reason);
        }

        public static ApprovalResult cancelled() {
            return new ApprovalResult(ApprovalStatus.CANCELLED, null);
        }

        public static ApprovalResult steered() {
            return new ApprovalResult(ApprovalStatus.STEERED, null);
        }

        public boolean isApproved() {
            return status == ApprovalStatus.APPROVED;
        }
    }

    public record ToolContext(
        UUID userId,
        ExerciseView exercise,
        long fenceEpoch,
        boolean readOnly,
        Map<String, String> observedHashes,
        BiFunction<String, Map<String, Object>, ApprovalResult> approvalGate,
        Function<String, SubagentOutcome> subagentRunner
    ) {}

    public record SubagentOutcome(UUID taskId, String summary) {}

    public record ToolOutcome(String content, UUID subagentTaskId) {}

    public List<ToolSpecification> specifications(boolean readOnly) {
        List<ToolSpecification> list = new ArrayList<>();
        list.add(ToolSpecification.builder()
            .name("list_files")
            .description("List workspace file paths and editable roots.")
            .parameters(JsonObjectSchema.builder().build())
            .build());
        list.add(ToolSpecification.builder()
            .name("read_file")
            .description("Read a workspace file (records its SHA-256 baseline required before edit_file).")
            .parameters(JsonObjectSchema.builder()
                .addStringProperty("path", "Workspace-relative file path")
                .required("path")
                .build())
            .build());
        list.add(ToolSpecification.builder()
            .name("grep")
            .description("Search text or regex across workspace files.")
            .parameters(JsonObjectSchema.builder()
                .addStringProperty("pattern", "Search text or regex pattern")
                .addStringProperty("path_prefix", "Optional path prefix filter")
                .addBooleanProperty("is_regex", "True to treat pattern as regex")
                .required("pattern")
                .build())
            .build());
        list.add(ToolSpecification.builder()
            .name("read_skill")
            .description("Load full markdown instructions for one of the user's enabled Skills listed in the system prompt.")
            .parameters(JsonObjectSchema.builder()
                .addStringProperty("name", "Exact skill name")
                .required("name")
                .build())
            .build());
        if (!webApiKey.isEmpty()) {
            list.add(ToolSpecification.builder()
                .name("web_search")
                .description("Search the public web for API/library documentation.")
                .parameters(JsonObjectSchema.builder()
                    .addStringProperty("query", "Search query")
                    .required("query")
                    .build())
                .build());
        }
        if (!readOnly) {
            list.add(ToolSpecification.builder()
                .name("edit_file")
                .description("Replace a unique exact substring in an editable file. Must call read_file first.")
                .parameters(JsonObjectSchema.builder()
                    .addStringProperty("path", "Workspace-relative path inside editableRoots")
                    .addStringProperty("old_text", "Exact unique text to replace")
                    .addStringProperty("new_text", "Replacement text")
                    .required("path", "old_text", "new_text")
                    .build())
                .build());
            list.add(ToolSpecification.builder()
                .name("write_file")
                .description("Create or overwrite an editable workspace file. If updating an existing file, call read_file first.")
                .parameters(JsonObjectSchema.builder()
                    .addStringProperty("path", "Workspace-relative path inside editableRoots")
                    .addStringProperty("content", "Full file content")
                    .required("path", "content")
                    .build())
                .build());
            list.add(ToolSpecification.builder()
                .name("bash")
                .description("Run a shell command inside the isolated dev container (e.g., mvn compile, git status).")
                .parameters(JsonObjectSchema.builder()
                    .addStringProperty("command", "Shell command to execute")
                    .addStringProperty("directory", "Optional relative subdirectory")
                    .required("command")
                    .build())
                .build());
            list.add(ToolSpecification.builder()
                .name("run_tests")
                .description("Run authoritative hidden acceptance tests for the current exercise stage.")
                .parameters(JsonObjectSchema.builder().build())
                .build());
            list.add(ToolSpecification.builder()
                .name("spawn_subagent")
                .description("Delegate a focused read-only codebase research or analysis question to a bounded subagent.")
                .parameters(JsonObjectSchema.builder()
                    .addStringProperty("prompt", "Clear read-only research task for the subagent")
                    .required("prompt")
                    .build())
                .build());
        }
        return list;
    }

    public ToolOutcome execute(ToolContext ctx, String name, String rawArgs) {
        try {
            JsonNode args = (rawArgs == null || rawArgs.isBlank()) ? mapper.createObjectNode() : mapper.readTree(rawArgs);
            return switch (name) {
                case "list_files" -> ok(execListFiles(ctx));
                case "read_file" -> ok(execReadFile(ctx, args.path("path").asText("")));
                case "grep" -> ok(execGrep(ctx, args));
                case "read_skill" -> ok(execReadSkill(ctx, args.path("name").asText("")));
                case "web_search" -> ok(execWebSearch(args.path("query").asText("")));
                case "edit_file" -> {
                    requireWritable(ctx);
                    yield ok(execEditFile(ctx, args));
                }
                case "write_file" -> {
                    requireWritable(ctx);
                    yield ok(execWriteFile(ctx, args));
                }
                case "bash" -> {
                    requireWritable(ctx);
                    yield ok(execBash(ctx, args));
                }
                case "run_tests" -> {
                    requireWritable(ctx);
                    yield ok(execRunTests(ctx));
                }
                case "spawn_subagent" -> {
                    requireWritable(ctx);
                    yield execSubagent(ctx, args.path("prompt").asText(""));
                }
                default -> ok(Map.of("error", "Unknown tool: " + name));
            };
        } catch (Exception ex) {
            return ok(Map.of("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
    }

    private Map<String, Object> execListFiles(ToolContext ctx) {
        FileTreeView tree = exercises.listFiles(ctx.userId(), ctx.exercise().id());
        return Map.of("revision", tree.revision(), "editableRoots", tree.editableRoots(), "paths", tree.paths());
    }

    private Map<String, Object> execReadFile(ToolContext ctx, String path) {
        FileContentView f = exercises.readFile(ctx.userId(), ctx.exercise().id(), path);
        ctx.observedHashes().put(f.path(), f.sha256());
        return Map.of("path", f.path(), "revision", f.revision(), "sha256", f.sha256(),
            "content", truncate(f.content(), MAX_TOOL_OUTPUT_CHARS));
    }

    private Map<String, Object> execGrep(ToolContext ctx, JsonNode args) {
        var res = exercises.grep(
            ctx.userId(), ctx.exercise().id(),
            args.path("pattern").asText(""),
            args.path("path_prefix").asText(""),
            args.path("is_regex").asBoolean(false),
            1, 80);
        return Map.of("revision", res.revision(), "truncated", res.truncated(), "lines", res.lines());
    }

    private Map<String, Object> execReadSkill(ToolContext ctx, String name) {
        return skills.readEnabledContent(ctx.userId(), name)
            .map(c -> Map.<String, Object>of("name", name, "content", truncate(c, SkillService.MAX_CONTENT_CHARS)))
            .orElseGet(() -> Map.of("error", "Enabled skill not found: " + name));
    }

    private Map<String, Object> execWebSearch(String query) throws Exception {
        if (webApiKey.isEmpty()) {
            return Map.of("error", "Web search is not configured");
        }
        String body = AppConfig.toJson(mapper, Map.of("api_key", webApiKey, "query", query, "max_results", 5));
        HttpRequest req = HttpRequest.newBuilder(URI.create(webBaseUrl + "/search"))
            .timeout(webTimeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<String> res = sharedHttpClient.send(req, HttpResponse.BodyHandlers.ofString());
        return Map.of("status", res.statusCode(), "body", truncate(res.body(), 12_000));
    }

    private Map<String, Object> execEditFile(ToolContext ctx, JsonNode args) {
        String path = args.path("path").asText("");
        String oldText = args.path("old_text").asText("");
        String newText = args.path("new_text").asText("");
        if (path.isBlank() || oldText.isEmpty()) {
            return Map.of("error", "path and non-empty old_text are required");
        }
        String observed = ctx.observedHashes().get(path);
        if (observed == null) {
            return Map.of("error", "READ_BEFORE_EDIT: call read_file on " + path + " before editing");
        }
        FileContentView current = exercises.readFile(ctx.userId(), ctx.exercise().id(), path);
        if (!observed.equals(current.sha256())) {
            return Map.of("error", "FILE_CHANGED_SINCE_READ: file changed externally, re-read before editing",
                "currentRevision", current.revision());
        }
        int first = current.content().indexOf(oldText);
        if (first < 0) {
            return Map.of("error", "old_text not found in " + path);
        }
        if (current.content().indexOf(oldText, first + 1) >= 0) {
            return Map.of("error", "old_text matches multiple locations in " + path + "; provide more context");
        }
        if ("ASK".equalsIgnoreCase(ctx.exercise().approvalMode())) {
            ApprovalResult approval = ctx.approvalGate().apply(
                "edit_file", Map.of("path", path, "old_text", oldText, "new_text", newText));
            if (!approval.isApproved()) {
                return approvalBlocked("edit_file on " + path, approval);
            }
        }
        String updated = current.content().substring(0, first) + newText + current.content().substring(first + oldText.length());
        FileTreeView tree = exercises.applyChangesInternal(
            ctx.userId(), ctx.exercise().id(), ctx.fenceEpoch(), current.revision(),
            "copilot edit " + path, List.of(new BatchChangeItem(path, "UPDATE", updated)));
        String newHash = tree.hashes().get(path);
        if (newHash != null) {
            ctx.observedHashes().put(path, newHash);
        }
        return Map.of("status", "APPLIED", "path", path, "revision", tree.revision());
    }

    private Map<String, Object> execWriteFile(ToolContext ctx, JsonNode args) {
        String path = args.path("path").asText("");
        String content = args.path("content").asText("");
        if (path.isBlank()) {
            return Map.of("error", "path is required");
        }
        FileTreeView existing = exercises.listFiles(ctx.userId(), ctx.exercise().id());
        if (existing.hashes().containsKey(path)) {
            String observed = ctx.observedHashes().get(path);
            if (observed == null) {
                return Map.of("error", "READ_BEFORE_EDIT: call read_file on existing file " + path + " before overwriting");
            }
            if (!observed.equals(existing.hashes().get(path))) {
                return Map.of("error", "FILE_CHANGED_SINCE_READ: re-read " + path + " before overwriting");
            }
        }
        if ("ASK".equalsIgnoreCase(ctx.exercise().approvalMode())) {
            ApprovalResult approval = ctx.approvalGate().apply(
                "write_file", Map.of("path", path, "bytes", content.length()));
            if (!approval.isApproved()) {
                return approvalBlocked("write_file on " + path, approval);
            }
        }
        FileTreeView tree = exercises.applyChangesInternal(
            ctx.userId(), ctx.exercise().id(), ctx.fenceEpoch(), existing.revision(),
            "copilot write " + path, List.of(new BatchChangeItem(path, "UPDATE", content)));
        String newHash = tree.hashes().get(path);
        if (newHash != null) {
            ctx.observedHashes().put(path, newHash);
        }
        return Map.of("status", "APPLIED", "path", path, "revision", tree.revision());
    }

    private Map<String, Object> execBash(ToolContext ctx, JsonNode args) {
        String command = args.path("command").asText("");
        String dir = args.path("directory").asText("");
        if (command.isBlank()) {
            return Map.of("error", "command is required");
        }
        if ("ASK".equalsIgnoreCase(ctx.exercise().approvalMode())) {
            ApprovalResult approval = ctx.approvalGate().apply(
                "bash", Map.of("command", command, "directory", dir));
            if (!approval.isApproved()) {
                return approvalBlocked("bash command", approval);
            }
        }
        CommandRunView res = exercises.runCommandSync(ctx.userId(), ctx.exercise().id(), ctx.fenceEpoch(), command, dir);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", res.state());
        out.put("exitCode", res.exitCode());
        out.put("resultRevision", res.resultRevision());
        out.put("changedPaths", res.changedPaths());
        out.put("output", truncate(res.output(), MAX_TOOL_OUTPUT_CHARS));
        return out;
    }

    private Map<String, Object> execRunTests(ToolContext ctx) {
        TestRunView res = exercises.runTestSync(ctx.userId(), ctx.exercise().id(), ctx.fenceEpoch());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("target", res.target());
        out.put("state", res.state());
        out.put("passed", res.passedCount());
        out.put("failed", res.failedCount());
        out.put("errors", res.errorCount());
        out.put("compileMs", res.compileMs());
        out.put("testMs", res.testMs());
        out.put("compileErrors", res.compileErrors());
        out.put("cases", res.cases());
        out.put("output", truncate(res.output(), 8000));
        return out;
    }

    private ToolOutcome execSubagent(ToolContext ctx, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return ok(Map.of("error", "prompt is required"));
        }
        SubagentOutcome outcome = ctx.subagentRunner().apply(prompt);
        String json = AppConfig.toJson(mapper, Map.of("subagentTaskId", outcome.taskId(), "summary", outcome.summary()));
        return new ToolOutcome(json, outcome.taskId());
    }

    /** Converts a non-approved ASK gate outcome into a tool result that fully explains the interrupt. */
    private static Map<String, Object> approvalBlocked(String action, ApprovalResult approval) {
        return switch (approval.status()) {
            case STEERED -> Map.of("status", "STEERED",
                "message", "User steered the conversation; " + action + " was not applied. Follow the new steer instruction.");
            case CANCELLED -> Map.of("status", "CANCELLED",
                "message", "Tool call cancelled while awaiting approval: " + action);
            case REJECTED -> {
                String reason = approval.reason() == null ? "" : approval.reason().trim();
                String message = "User rejected " + action;
                if (!reason.isEmpty()) {
                    message += ". User reason: " + reason;
                }
                yield Map.of("status", "REJECTED", "message", message);
            }
            case APPROVED -> throw new IllegalStateException("Approved result must not be blocked");
        };
    }

    private ToolOutcome ok(Object payload) {
        return new ToolOutcome(AppConfig.toJson(mapper, payload), null);
    }

    private static void requireWritable(ToolContext ctx) {
        if (ctx.readOnly()) {
            throw new IllegalStateException("Subagent is strictly read-only");
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "\n... [truncated]";
    }
}
