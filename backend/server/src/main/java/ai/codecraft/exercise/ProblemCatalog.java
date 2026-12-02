package ai.codecraft.exercise;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Dynamically discovers flattened problems (problems/<id>/problem.json + README.md + CHALLENGE.md). */
@Service
public class ProblemCatalog {
    private static final Logger LOG = LoggerFactory.getLogger(ProblemCatalog.class);

    private final Path problemsRoot;
    private final ObjectMapper mapper;
    private volatile Map<String, ProblemDefinition> catalog = Map.of();

    public ProblemCatalog(AppProperties properties, ObjectMapper mapper) {
        this.mapper = mapper;
        this.problemsRoot = resolveProblemsDir(properties.problemsDir());
        loadCatalog();
    }

    public record ProblemSummary(
        String id,
        String title,
        String challengeTitle,
        String difficulty,
        String language,
        int durationSeconds,
        List<String> editableRoots,
        int baseTestCount,
        int challengeTestCount
    ) {}

    public record ProblemDefinition(
        ProblemSummary summary,
        String baseReadme,
        String challengeReadme,
        int timeoutSeconds
    ) {}

    public synchronized void reload() {
        loadCatalog();
    }

    private void loadCatalog() {
        if (!Files.isDirectory(problemsRoot)) {
            LOG.warn("Problems directory not found: {}", problemsRoot.toAbsolutePath());
            this.catalog = Map.of();
            return;
        }
        Map<String, ProblemDefinition> next = new LinkedHashMap<>();
        try (var stream = Files.list(problemsRoot)) {
            List<Path> dirs = stream.filter(Files::isDirectory)
                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                .toList();
            for (Path dir : dirs) {
                Path meta = dir.resolve("problem.json");
                if (!Files.isRegularFile(meta)) {
                    continue;
                }
                ProblemDefinition def = parseProblem(dir, meta);
                next.put(def.summary().id(), def);
            }
            this.catalog = Collections.unmodifiableMap(next);
        } catch (IOException ex) {
            LOG.warn("Failed to scan problems directory: {}", ex.getMessage());
        }
    }

    public List<ProblemSummary> list() {
        return catalog.values().stream().map(ProblemDefinition::summary).toList();
    }

    public ProblemDefinition require(String problemId) {
        ProblemDefinition def = catalog.get(problemId);
        if (def == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Problem not found: " + problemId);
        }
        return def;
    }

    private ProblemDefinition parseProblem(Path dir, Path metaFile) throws IOException {
        JsonNode root = mapper.readTree(Files.readString(metaFile, StandardCharsets.UTF_8));
        String id = root.path("id").asText(dir.getFileName().toString());
        String title = root.path("title").asText(id);
        String challengeTitle = root.path("challengeTitle").asText("Challenge");
        String difficulty = root.path("difficulty").asText("MEDIUM");
        String language = root.path("language").asText("java");
        int duration = root.path("durationSeconds").asInt(2700);
        int timeout = root.path("runtime").path("timeoutSeconds").asInt(30);

        List<String> editableRoots = new ArrayList<>();
        JsonNode rootsNode = root.path("editableRoots");
        if (rootsNode.isArray()) {
            for (JsonNode n : rootsNode) {
                editableRoots.add(n.asText());
            }
        }
        if (editableRoots.isEmpty()) {
            editableRoots.add("src/main/java");
            editableRoots.add("src/test/java");
        }
        int baseCount = root.path("suites").path("base").path("tests").size();
        int chalCount = root.path("suites").path("challenge").path("tests").size();

        String baseReadme = readFileOrEmpty(dir.resolve("README.md"));
        String challengeReadme = readFileOrEmpty(dir.resolve("CHALLENGE.md"));
        ProblemSummary summary = new ProblemSummary(
            id, title, challengeTitle, difficulty, language, duration, List.copyOf(editableRoots), baseCount, chalCount);
        return new ProblemDefinition(summary, baseReadme, challengeReadme, timeout);
    }

    private static String readFileOrEmpty(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
        } catch (IOException ex) {
            return "";
        }
    }

    private static Path resolveProblemsDir(String configured) {
        String raw = configured == null || configured.isBlank() ? "problems" : configured;
        Path direct = Path.of(raw);
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(raw);
        if (Files.isDirectory(parent)) {
            return parent;
        }
        Path grandParent = Path.of("..", "..").resolve(raw);
        if (Files.isDirectory(grandParent)) {
            return grandParent;
        }
        return direct;
    }
}
