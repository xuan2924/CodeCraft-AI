package ai.codecraft.model;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.model.ModelDtos.ModelConfigRequest;
import ai.codecraft.model.ModelDtos.ModelConfigView;
import ai.codecraft.model.ModelDtos.ModelProtocol;
import ai.codecraft.model.ModelDtos.ModelTarget;
import ai.codecraft.model.ModelDtos.UsageSummary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ModelConfigService {
    private final JdbcClient jdbc;
    private final SecretCipher cipher;
    private final SsrfGuard ssrfGuard;

    public ModelConfigService(JdbcClient jdbc, SecretCipher cipher, SsrfGuard ssrfGuard) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.ssrfGuard = ssrfGuard;
    }

    public List<ModelConfigView> listPersonal(UserSession user) {
        return jdbc.sql("""
            SELECT id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id,
                   api_key_ciphertext, api_key_iv, context_window, max_output_tokens, thinking_mode,
                   reasoning_effort, thinking_budget_tokens, temperature, updated_at
            FROM model_configs WHERE scope = 'PERSONAL' AND owner_user_id = ? ORDER BY created_at ASC
            """)
            .param(user.userId())
            .query(this::mapView)
            .list();
    }

    public List<ModelConfigView> listPlatform(UserSession admin) {
        AuthService.requireAdmin(admin);
        return jdbc.sql("""
            SELECT id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id,
                   api_key_ciphertext, api_key_iv, context_window, max_output_tokens, thinking_mode,
                   reasoning_effort, thinking_budget_tokens, temperature, updated_at
            FROM model_configs WHERE scope = 'PLATFORM' ORDER BY created_at ASC
            """)
            .query(this::mapView)
            .list();
    }

    public ModelConfigView createPersonal(UserSession user, ModelConfigRequest req) {
        return insert("PERSONAL", user.userId(), null, req);
    }

    public ModelConfigView upsertPlatform(UserSession admin, String roleBinding, ModelConfigRequest req) {
        AuthService.requireAdmin(admin);
        if (!"INTERVIEWER".equals(roleBinding) && !"EVALUATOR".equals(roleBinding)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "roleBinding must be INTERVIEWER or EVALUATOR");
        }
        Optional<UUID> existing = jdbc.sql(
            "SELECT id FROM model_configs WHERE scope = 'PLATFORM' AND role_binding = ?")
            .param(roleBinding)
            .query(UUID.class)
            .optional();
        if (existing.isPresent()) {
            return updateRow(existing.get(), null, "PLATFORM", roleBinding, req);
        }
        return insert("PLATFORM", null, roleBinding, req);
    }

    public ModelConfigView updatePersonal(UserSession user, UUID configId, ModelConfigRequest req) {
        verifyPersonalOwner(user.userId(), configId);
        return updateRow(configId, user.userId(), "PERSONAL", null, req);
    }

    public void deletePersonal(UserSession user, UUID configId) {
        int rows = jdbc.sql("DELETE FROM model_configs WHERE id = ? AND scope = 'PERSONAL' AND owner_user_id = ?")
            .params(configId, user.userId())
            .update();
        if (rows == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Model config not found");
        }
    }

    public ModelTarget resolvePersonal(UUID userId, UUID configId) {
        return jdbc.sql("""
            SELECT id, owner_user_id, scope, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv,
                   context_window, max_output_tokens, thinking_mode, reasoning_effort, thinking_budget_tokens, temperature
            FROM model_configs WHERE id = ? AND scope = 'PERSONAL' AND owner_user_id = ?
            """)
            .params(configId, userId)
            .query(this::mapTarget)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Personal model configuration not found"));
    }

    public Optional<ModelTarget> resolveDefaultPersonal(UUID userId) {
        return jdbc.sql("""
            SELECT id, owner_user_id, scope, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv,
                   context_window, max_output_tokens, thinking_mode, reasoning_effort, thinking_budget_tokens, temperature
            FROM model_configs WHERE scope = 'PERSONAL' AND owner_user_id = ? ORDER BY created_at ASC LIMIT 1
            """)
            .param(userId)
            .query(this::mapTarget)
            .optional();
    }

    /** Resolves PLATFORM role model strictly; never falls back to a candidate's personal API key. */
    public ModelTarget resolvePlatformRole(String roleBinding) {
        return jdbc.sql("""
            SELECT id, owner_user_id, scope, name, preset, protocol, base_url, model_id, api_key_ciphertext, api_key_iv,
                   context_window, max_output_tokens, thinking_mode, reasoning_effort, thinking_budget_tokens, temperature
            FROM model_configs WHERE scope = 'PLATFORM' AND role_binding = ?
            """)
            .param(roleBinding)
            .query(this::mapTarget)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.MODEL_UNAVAILABLE,
                "Platform model not configured for role: " + roleBinding));
    }

    public void recordUsage(UUID userId, UUID exerciseId, String source, ModelTarget target,
                            int inTok, int cachedTok, int outTok, long latencyMs, String status) {
        String usageScope = resolveUsageScope(source, target);
        UUID configId = target == null ? null : target.configId();
        String modelId = target != null && target.modelId() != null ? target.modelId() : "unknown";
        String protocol = target != null && target.protocol() != null ? target.protocol().name() : "UNKNOWN";
        jdbc.sql("""
            INSERT INTO llm_usage_logs
              (id, user_id, exercise_id, model_config_id, scope, source, model_id, protocol,
               input_tokens, cached_tokens, output_tokens, latency_ms, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)
            .params(UUID.randomUUID(), userId, exerciseId, configId, usageScope, source, modelId, protocol,
                Math.max(0, inTok), Math.max(0, cachedTok), Math.max(0, outTok), Math.max(0L, latencyMs), status)
            .update();
    }

    public UsageSummary usageSummary(UUID userId, UUID exerciseId) {
        String sql = exerciseId == null
            ? "SELECT count(*), coalesce(sum(input_tokens),0), coalesce(sum(cached_tokens),0), coalesce(sum(output_tokens),0) FROM llm_usage_logs WHERE user_id = ? AND scope = 'PERSONAL'"
            : "SELECT count(*), coalesce(sum(input_tokens),0), coalesce(sum(cached_tokens),0), coalesce(sum(output_tokens),0) FROM llm_usage_logs WHERE user_id = ? AND scope = 'PERSONAL' AND exercise_id = ?";
        var spec = jdbc.sql(sql);
        spec = exerciseId == null ? spec.param(userId) : spec.params(userId, exerciseId);
        return spec.query((rs, i) -> new UsageSummary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))).single();
    }

    public UsageSummary platformUsageSummary(UserSession admin, UUID modelConfigId) {
        AuthService.requireAdmin(admin);
        String sql = modelConfigId == null
            ? "SELECT count(*), coalesce(sum(input_tokens),0), coalesce(sum(cached_tokens),0), coalesce(sum(output_tokens),0) FROM llm_usage_logs WHERE scope = 'PLATFORM'"
            : "SELECT count(*), coalesce(sum(input_tokens),0), coalesce(sum(cached_tokens),0), coalesce(sum(output_tokens),0) FROM llm_usage_logs WHERE scope = 'PLATFORM' AND model_config_id = ?";
        var spec = jdbc.sql(sql);
        spec = modelConfigId == null ? spec : spec.param(modelConfigId);
        return spec.query((rs, i) -> new UsageSummary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))).single();
    }

    private ModelConfigView insert(String scope, UUID ownerId, String roleBinding, ModelConfigRequest req) {
        validateRequest(req, true);
        UUID id = UUID.randomUUID();
        String aad = aadFor(ownerId, id);
        var sealed = cipher.encrypt(req.apiKey().trim(), aad);
        String cleanUrl = ssrfGuard.validateBaseUrl(req.baseUrl()).toString();
        jdbc.sql("""
            INSERT INTO model_configs
              (id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id,
               api_key_ciphertext, api_key_iv, context_window, max_output_tokens, thinking_mode,
               reasoning_effort, thinking_budget_tokens, temperature)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)
            .params(id, ownerId, scope, roleBinding, req.name().trim(),
                defaultPreset(req.preset()), req.protocol().name(), cleanUrl, req.modelId().trim(),
                sealed.ciphertext(), sealed.iv(),
                req.contextWindow() != null ? req.contextWindow() : 128000,
                req.maxOutputTokens() != null ? req.maxOutputTokens() : 8192,
                normalizeThinking(req.thinkingMode()),
                req.reasoningEffort(), req.thinkingBudgetTokens(), req.temperature())
            .update();
        return findViewById(id);
    }

    private ModelConfigView updateRow(UUID id, UUID ownerId, String scope, String roleBinding, ModelConfigRequest req) {
        validateRequest(req, false);
        String cleanUrl = ssrfGuard.validateBaseUrl(req.baseUrl()).toString();
        if (req.apiKey() != null && !req.apiKey().isBlank()) {
            var sealed = cipher.encrypt(req.apiKey().trim(), aadFor(ownerId, id));
            jdbc.sql("""
                UPDATE model_configs
                SET name=?, preset=?, protocol=?, base_url=?, model_id=?, api_key_ciphertext=?, api_key_iv=?,
                    context_window=?, max_output_tokens=?, thinking_mode=?, reasoning_effort=?,
                    thinking_budget_tokens=?, temperature=?, role_binding=?, updated_at=now()
                WHERE id=? AND scope=?
                """)
                .params(req.name().trim(), defaultPreset(req.preset()), req.protocol().name(), cleanUrl,
                    req.modelId().trim(), sealed.ciphertext(), sealed.iv(),
                    req.contextWindow() != null ? req.contextWindow() : 128000,
                    req.maxOutputTokens() != null ? req.maxOutputTokens() : 8192,
                    normalizeThinking(req.thinkingMode()), req.reasoningEffort(), req.thinkingBudgetTokens(),
                    req.temperature(), roleBinding, id, scope)
                .update();
        } else {
            jdbc.sql("""
                UPDATE model_configs
                SET name=?, preset=?, protocol=?, base_url=?, model_id=?,
                    context_window=?, max_output_tokens=?, thinking_mode=?, reasoning_effort=?,
                    thinking_budget_tokens=?, temperature=?, role_binding=?, updated_at=now()
                WHERE id=? AND scope=?
                """)
                .params(req.name().trim(), defaultPreset(req.preset()), req.protocol().name(), cleanUrl,
                    req.modelId().trim(),
                    req.contextWindow() != null ? req.contextWindow() : 128000,
                    req.maxOutputTokens() != null ? req.maxOutputTokens() : 8192,
                    normalizeThinking(req.thinkingMode()), req.reasoningEffort(), req.thinkingBudgetTokens(),
                    req.temperature(), roleBinding, id, scope)
                .update();
        }
        return findViewById(id);
    }

    private ModelConfigView findViewById(UUID id) {
        return jdbc.sql("""
            SELECT id, owner_user_id, scope, role_binding, name, preset, protocol, base_url, model_id,
                   api_key_ciphertext, api_key_iv, context_window, max_output_tokens, thinking_mode,
                   reasoning_effort, thinking_budget_tokens, temperature, updated_at
            FROM model_configs WHERE id = ?
            """)
            .param(id)
            .query(this::mapView)
            .single();
    }

    private void verifyPersonalOwner(UUID userId, UUID configId) {
        Integer found = jdbc.sql("SELECT count(*) FROM model_configs WHERE id = ? AND scope = 'PERSONAL' AND owner_user_id = ?")
            .params(configId, userId)
            .query(Integer.class)
            .single();
        if (found == null || found == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Model config not found");
        }
    }

    private void validateRequest(ModelConfigRequest req, boolean requireKey) {
        if (req == null || req.name() == null || req.name().isBlank()
            || req.modelId() == null || req.modelId().isBlank() || req.protocol() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "name, protocol, baseUrl, and modelId are required");
        }
        if (requireKey && (req.apiKey() == null || req.apiKey().isBlank())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "apiKey is required");
        }
        int maxOut = req.maxOutputTokens() == null ? 8192 : req.maxOutputTokens();
        if (maxOut < 64 || maxOut > 65536) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "maxOutputTokens must be 64..65536");
        }
        if ("ON".equalsIgnoreCase(req.thinkingMode()) && req.protocol() == ModelProtocol.ANTHROPIC) {
            int budget = req.thinkingBudgetTokens() == null ? 1024 : req.thinkingBudgetTokens();
            if (budget < 1024 || budget >= maxOut) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "Anthropic thinkingBudgetTokens must be 1024..(maxOutputTokens-1)");
            }
        }
    }

    private ModelConfigView mapView(ResultSet rs, int rowNum) throws SQLException {
        UUID id = UUID.fromString(rs.getString("id"));
        String ownerStr = rs.getString("owner_user_id");
        UUID ownerId = ownerStr == null ? null : UUID.fromString(ownerStr);
        String key = cipher.decrypt(rs.getBytes("api_key_ciphertext"), rs.getBytes("api_key_iv"), aadFor(ownerId, id));
        return new ModelConfigView(
            id,
            rs.getString("scope"),
            rs.getString("role_binding"),
            rs.getString("name"),
            rs.getString("preset"),
            ModelProtocol.valueOf(rs.getString("protocol")),
            rs.getString("base_url"),
            rs.getString("model_id"),
            SecretCipher.mask(key),
            rs.getInt("context_window"),
            rs.getInt("max_output_tokens"),
            rs.getString("thinking_mode"),
            rs.getString("reasoning_effort"),
            (Integer) rs.getObject("thinking_budget_tokens"),
            (Double) rs.getObject("temperature"),
            rs.getTimestamp("updated_at").toInstant()
        );
    }

    private ModelTarget mapTarget(ResultSet rs, int rowNum) throws SQLException {
        UUID id = UUID.fromString(rs.getString("id"));
        String ownerStr = rs.getString("owner_user_id");
        UUID ownerId = ownerStr == null ? null : UUID.fromString(ownerStr);
        String key = cipher.decrypt(rs.getBytes("api_key_ciphertext"), rs.getBytes("api_key_iv"), aadFor(ownerId, id));
        return new ModelTarget(
            id,
            ownerId,
            rs.getString("scope"),
            rs.getString("name"),
            rs.getString("preset"),
            ModelProtocol.valueOf(rs.getString("protocol")),
            rs.getString("base_url"),
            rs.getString("model_id"),
            key,
            rs.getInt("context_window"),
            rs.getInt("max_output_tokens"),
            "ON".equals(rs.getString("thinking_mode")),
            rs.getString("reasoning_effort"),
            (Integer) rs.getObject("thinking_budget_tokens"),
            (Double) rs.getObject("temperature")
        );
    }

    private static String resolveUsageScope(String source, ModelTarget target) {
        if ("INTERVIEWER".equalsIgnoreCase(source) || "EVALUATOR".equalsIgnoreCase(source)) {
            return "PLATFORM";
        }
        if (target != null && target.isPlatform()) {
            return "PLATFORM";
        }
        return "PERSONAL";
    }

    private static String aadFor(UUID ownerId, UUID configId) {
        return (ownerId == null ? "PLATFORM" : ownerId.toString()) + ":" + configId;
    }

    private static String defaultPreset(String preset) {
        return preset == null || preset.isBlank() ? "CUSTOM" : preset.trim().toUpperCase();
    }

    private static String normalizeThinking(String mode) {
        return "ON".equalsIgnoreCase(mode) ? "ON" : "OFF";
    }
}
