package ai.codecraft.auth;

import ai.codecraft.common.Secrets;
import java.time.Instant;
import java.util.UUID;

public final class AuthModels {
    private AuthModels() {}

    public record UserSession(UUID userId, String username, String role, String tokenHash) {
        public boolean isAdmin() {
            return "ADMIN".equals(role);
        }
    }

    public record UserView(UUID id, String username, String role, boolean disabled, Instant createdAt) {}

    /** Typed session identity shared by {@code /api/auth/login} and {@code /api/auth/me}. */
    public record SessionUserView(UUID id, String username, String role) {
        public static SessionUserView from(UserView user) {
            return new SessionUserView(user.id(), user.username(), user.role());
        }
    }

    public record LoginRequest(String username, String password) {
        @Override
        public String toString() {
            return "LoginRequest[username=" + username + ", password=" + Secrets.mask(password) + "]";
        }
    }

    public record CreateUserRequest(String username, String password, String role) {
        @Override
        public String toString() {
            return "CreateUserRequest[username=" + username
                + ", password=" + Secrets.mask(password)
                + ", role=" + role
                + "]";
        }
    }

    public record ChangePasswordRequest(String currentPassword, String newPassword) {
        @Override
        public String toString() {
            return "ChangePasswordRequest[currentPassword=" + Secrets.mask(currentPassword)
                + ", newPassword=" + Secrets.mask(newPassword)
                + "]";
        }
    }

    public record ResetPasswordRequest(String newPassword) {
        @Override
        public String toString() {
            return "ResetPasswordRequest[newPassword=" + Secrets.mask(newPassword) + "]";
        }
    }
}
