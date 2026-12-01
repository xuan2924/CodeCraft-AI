package ai.codecraft.auth;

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

    public record LoginRequest(String username, String password) {}

    public record CreateUserRequest(String username, String password, String role) {}

    public record ChangePasswordRequest(String currentPassword, String newPassword) {}

    public record ResetPasswordRequest(String newPassword) {}
}
