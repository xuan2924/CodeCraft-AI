package ai.codecraft.modules.copilot.service;

import ai.codecraft.common.exception.BusinessException;
import ai.codecraft.modules.copilot.model.dto.CopilotSkillResultDTO;
import ai.codecraft.modules.copilot.model.exception.CopilotErrorCode;
import ai.codecraft.modules.skills.model.dto.SkillPackageRequest;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ai.codecraft.modules.copilot.model.dto.CopilotToolExecutionDTO;
import com.fasterxml.jackson.databind.ObjectReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class CopilotSkillTools {
    private static final Set<String> FIELDS = Set.of("skill_id", "path", "offset", "limit");
    private final CopilotEvidenceStore evidence;
    private final ObjectMapper json;
    private final ObjectReader arguments;
    public CopilotSkillTools(CopilotEvidenceStore evidence, @Qualifier("workspaceJson") ObjectMapper json) {
        this.evidence = evidence; this.json = json;
        arguments = json.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }
    public String execute(String taskId, String worker, String input) throws JsonProcessingException {
        return executeOutcome(taskId, worker, input).body();
    }
    public CopilotToolExecutionDTO executeOutcome(String taskId, String worker, String input) throws JsonProcessingException {
        try {
            if (input == null || input.getBytes(StandardCharsets.UTF_8).length > 4096) throw invalid();
            JsonNode value;
            try { value = arguments.readValue(input); }
            catch (JsonProcessingException malformed) { throw new BusinessException(CopilotErrorCode.COPILOT_INVALID_REQUEST, malformed); }
            if (value == null || !value.isObject() || !value.path("skill_id").isTextual()) throw invalid();
            var fields = value.fieldNames();
            while (fields.hasNext()) if (!FIELDS.contains(fields.next())) throw invalid();
            String skill = value.path("skill_id").textValue();
            if (!skill.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw invalid();
            if (value.has("path") && !value.get("path").isTextual()) throw invalid();
            String path = value.has("path") ? value.get("path").textValue() : "SKILL.md";
            int offset = integer(value, "offset", 0); int limit = integer(value, "limit", 65536);
            if (offset < 0 || limit < 128 || limit > 65536) throw invalid();
            var source = evidence.readSkill(taskId, worker, skill);
            var bundle = json.readValue(source.filesPayload(), SkillPackageRequest.class);
            var file = bundle.files().stream().filter(item -> item.path().equals(path)).findFirst().orElseThrow(CopilotSkillTools::invalid);
            byte[] bytes = file.content().getBytes(StandardCharsets.UTF_8);
            if (offset > bytes.length || offset < bytes.length && (bytes[offset] & 0xc0) == 0x80) throw invalid();
            int end = offset + Math.min(bytes.length - offset, limit);
            while (end > offset && end < bytes.length && (bytes[end] & 0xc0) == 0x80) end--;
            return CopilotToolExecutionDTO.completed("OK", json.writeValueAsString(new CopilotSkillResultDTO("OK", skill, source.versionId(), path, offset,
                end == bytes.length ? null : end, bytes.length, end < bytes.length, new String(bytes, offset, end - offset, StandardCharsets.UTF_8))));
        } catch (BusinessException failure) { return CopilotToolExecutionDTO.completed(failure.code(), json.writeValueAsString(Map.of("code", failure.code()))); }
    }
    private int integer(JsonNode value, String field, int fallback) {
        if (!value.has(field)) return fallback;
        if (!value.get(field).isIntegralNumber() || !value.get(field).canConvertToInt()) throw invalid();
        return value.get(field).intValue();
    }
    private static BusinessException invalid() { return new BusinessException(CopilotErrorCode.COPILOT_INVALID_REQUEST); }
}
