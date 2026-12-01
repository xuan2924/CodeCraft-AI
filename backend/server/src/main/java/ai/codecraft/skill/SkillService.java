package ai.codecraft.skill;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Progressive Skills store: metadata injected into Copilot system prompt; full content loaded via read_skill. */
@Service
public class SkillService {
    private static final int MAX_SKILLS_PER_USER = 50;
    private static final int MAX_CONTENT_CHARS = 32_000;

    private final JdbcClient jdbc;

    public SkillService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record SkillView(UUID id, String name, String description, String content, boolean enabled, Instant updatedAt) {}

    public record SkillMeta(String name, String description) {}

    public record SkillRequest(String name, String description, String content, Boolean enabled) {}

    public List<SkillView> list(UserSession user) {
        return jdbc.sql("""
            SELECT id, name, description, content, enabled, updated_at
            FROM user_skills WHERE user_id = ? ORDER BY name ASC
            """)
            .param(user.userId())
            .query(this::mapView)
            .list();
    }

    public List<SkillMeta> listEnabledMeta(UUID userId) {
        return jdbc.sql("""
            SELECT name, description FROM user_skills
            WHERE user_id = ? AND enabled = true ORDER BY name ASC
            """)
            .param(userId)
            .query((rs, i) -> new SkillMeta(rs.getString("name"), rs.getString("description")))
            .list();
    }

    public Optional<String> readEnabledContent(UUID userId, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return jdbc.sql("""
            SELECT content FROM user_skills
            WHERE user_id = ? AND enabled = true AND lower(name) = lower(?)
            """)
            .params(userId, name.trim())
            .query(String.class)
            .optional();
    }

    public SkillView create(UserSession user, SkillRequest req) {
        validate(req);
        Integer count = jdbc.sql("SELECT count(*) FROM user_skills WHERE user_id = ?")
            .param(user.userId()).query(Integer.class).single();
        if (count != null && count >= MAX_SKILLS_PER_USER) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Maximum skill limit reached (" + MAX_SKILLS_PER_USER + ")");
        }
        UUID id = UUID.randomUUID();
        boolean enabled = req.enabled() == null || req.enabled();
        try {
            jdbc.sql("""
                INSERT INTO user_skills (id, user_id, name, description, content, enabled)
                VALUES (?, ?, ?, ?, ?, ?)
                """)
                .params(id, user.userId(), req.name().trim(), req.description().trim(), req.content(), enabled)
                .update();
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "Skill name already exists");
        }
        return findOwned(user.userId(), id);
    }

    public SkillView update(UserSession user, UUID id, SkillRequest req) {
        validate(req);
        boolean enabled = req.enabled() == null || req.enabled();
        try {
            int rows = jdbc.sql("""
                UPDATE user_skills
                SET name = ?, description = ?, content = ?, enabled = ?, updated_at = now()
                WHERE id = ? AND user_id = ?
                """)
                .params(req.name().trim(), req.description().trim(), req.content(), enabled, id, user.userId())
                .update();
            if (rows == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "Skill not found");
            }
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "Skill name already exists");
        }
        return findOwned(user.userId(), id);
    }

    public void delete(UserSession user, UUID id) {
        int rows = jdbc.sql("DELETE FROM user_skills WHERE id = ? AND user_id = ?")
            .params(id, user.userId())
            .update();
        if (rows == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Skill not found");
        }
    }

    private SkillView findOwned(UUID userId, UUID id) {
        return jdbc.sql("""
            SELECT id, name, description, content, enabled, updated_at
            FROM user_skills WHERE id = ? AND user_id = ?
            """)
            .params(id, userId)
            .query(this::mapView)
            .single();
    }

    private void validate(SkillRequest req) {
        if (req == null || req.name() == null || req.name().isBlank()
            || req.description() == null || req.description().isBlank()
            || req.content() == null || req.content().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "name, description, and content are required");
        }
        if (req.name().trim().length() > 64 || req.description().trim().length() > 240) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Skill name/description exceeds max length");
        }
        if (req.content().length() > MAX_CONTENT_CHARS) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Skill content exceeds 32KB");
        }
    }

    private SkillView mapView(ResultSet rs, int rowNum) throws SQLException {
        return new SkillView(
            UUID.fromString(rs.getString("id")),
            rs.getString("name"),
            rs.getString("description"),
            rs.getString("content"),
            rs.getBoolean("enabled"),
            rs.getTimestamp("updated_at").toInstant()
        );
    }
}
