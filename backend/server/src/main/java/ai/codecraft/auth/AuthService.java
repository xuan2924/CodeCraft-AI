package ai.codecraft.auth;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthModels.UserView;
import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.common.Secrets;
import ai.codecraft.redis.RedisStateService;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AuthService {
    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);
    private static final SecureRandom RNG = new SecureRandom();

    private final JdbcClient jdbc;
    private final RedisStateService redis;
    private final AppProperties properties;

    public AuthService(JdbcClient jdbc, RedisStateService redis, AppProperties properties) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void bootstrapAdminIfEmpty() {
        Integer count = jdbc.sql("SELECT count(*) FROM users").query(Integer.class).single();
        if (count != null && count > 0) {
            return;
        }
        String username = properties.bootstrapAdminUsername();
        String password = properties.bootstrapAdminPassword();
        if (username == null || username.isBlank()
                || password == null || password.isBlank()
                || password.length() < 8 || password.length() > 128) {
            LOG.warn("Database has no users and bootstrap admin credentials are missing");
            return;
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, ?, 'ADMIN')")
            .params(id, username.trim(), PasswordHasher.hash(password))
            .update();
        LOG.info("Bootstrapped initial ADMIN user '{}'", username.trim());
    }

    public record LoginResult(String rawToken, UserView user) {
        @Override
        public String toString() {
            return "LoginResult[rawToken=" + Secrets.mask(rawToken) + ", user=" + user + "]";
        }
    }

    public LoginResult login(String username, String password, String clientIp) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Username and password are required");
        }
        String cleanUser = username.trim();
        redis.checkRateLimit("login", clientIp + ":" + cleanUser, 10, 0.2);

        record DbUser(UUID id, String username, String passwordHash, String role, boolean disabled, Instant createdAt) {}
        Optional<DbUser> row = jdbc.sql(
            "SELECT id, username, password_hash, role, disabled, created_at FROM users WHERE username = ?")
            .param(cleanUser)
            .query((rs, i) -> new DbUser(
                UUID.fromString(rs.getString("id")),
                rs.getString("username"),
                rs.getString("password_hash"),
                rs.getString("role"),
                rs.getBoolean("disabled"),
                rs.getTimestamp("created_at").toInstant()))
            .optional();

        if (row.isEmpty() || row.get().disabled() || !PasswordHasher.verify(password, row.get().passwordHash())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid username or password");
        }
        DbUser u = row.get();
        byte[] raw = new byte[32];
        RNG.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String tokenHash = PasswordHasher.sha256Hex(token);
        redis.saveSession(tokenHash, u.id().toString(), u.username(), u.role());
        return new LoginResult(token, new UserView(u.id(), u.username(), u.role(), u.disabled(), u.createdAt()));
    }

    public Optional<UserSession> authenticate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String hash = PasswordHasher.sha256Hex(rawToken);
        return redis.getSession(hash).map(map -> new UserSession(
            UUID.fromString(String.valueOf(map.get("userId"))),
            String.valueOf(map.get("username")),
            String.valueOf(map.get("role")),
            hash
        ));
    }

    public void logout(UserSession session) {
        if (session != null) {
            redis.deleteSession(session.tokenHash());
        }
    }

    public void changePassword(UserSession session, String currentPassword, String newPassword) {
        validatePassword(newPassword);
        String stored = jdbc.sql("SELECT password_hash FROM users WHERE id = ?")
            .param(session.userId())
            .query(String.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "User not found"));
        if (!PasswordHasher.verify(currentPassword, stored)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Current password is incorrect");
        }
        jdbc.sql("UPDATE users SET password_hash = ?, updated_at = now() WHERE id = ?")
            .params(PasswordHasher.hash(newPassword), session.userId())
            .update();
    }

    public List<UserView> listUsers(UserSession admin) {
        requireAdmin(admin);
        return jdbc.sql("SELECT id, username, role, disabled, created_at FROM users ORDER BY created_at ASC")
            .query((rs, i) -> new UserView(
                UUID.fromString(rs.getString("id")),
                rs.getString("username"),
                rs.getString("role"),
                rs.getBoolean("disabled"),
                rs.getTimestamp("created_at").toInstant()))
            .list();
    }

    public UserView createUser(UserSession admin, String username, String password, String role) {
        requireAdmin(admin);
        if (username == null || !username.trim().matches("[a-zA-Z0-9_-]{3,32}")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Username must be 3-32 ASCII letters, digits, _ or -");
        }
        validatePassword(password);
        String cleanRole = "ADMIN".equalsIgnoreCase(role) ? "ADMIN" : "USER";
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, ?, ?)")
                .params(id, username.trim(), PasswordHasher.hash(password), cleanRole)
                .update();
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "Username already exists");
        }
        return new UserView(id, username.trim(), cleanRole, false, Instant.now());
    }

    public void resetPassword(UserSession admin, UUID targetUserId, String newPassword) {
        requireAdmin(admin);
        validatePassword(newPassword);
        int updated = jdbc.sql("UPDATE users SET password_hash = ?, updated_at = now() WHERE id = ?")
            .params(PasswordHasher.hash(newPassword), targetUserId)
            .update();
        if (updated == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "User not found");
        }
    }

    public void setDisabled(UserSession admin, UUID targetUserId, boolean disabled) {
        requireAdmin(admin);
        if (admin.userId().equals(targetUserId) && disabled) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Cannot disable yourself");
        }
        int updated = jdbc.sql("UPDATE users SET disabled = ?, updated_at = now() WHERE id = ?")
            .params(disabled, targetUserId)
            .update();
        if (updated == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "User not found");
        }
    }

    public static void requireAdmin(UserSession session) {
        if (session == null || !session.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Admin role required");
        }
    }

    private void validatePassword(String password) {
        if (password == null || password.length() < 8 || password.length() > 128) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Password must be 8-128 characters");
        }
    }
}
