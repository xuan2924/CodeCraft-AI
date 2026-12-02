package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.codecraft.auth.AuthController;
import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.LoginRequest;
import ai.codecraft.auth.AuthModels.SessionUserView;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthModels.UserView;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.ApiResponse;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthControllerTypedDtosTest {

    @Test
    void meReturnsTypedSessionUserViewInsteadOfRawMap() {
        AuthController controller = new AuthController(mock(AuthService.class));
        UUID userId = UUID.randomUUID();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/auth/me");
        req.setAttribute(AuthInterceptor.SESSION_ATTR, new UserSession(userId, "alice", "USER", "hash"));

        ApiResponse<SessionUserView> response = controller.me(req);

        assertThat(response.data()).isEqualTo(new SessionUserView(userId, "alice", "USER"));
    }

    @Test
    void loginReturnsTheSameTypedSessionUserShapeAsMe() {
        AuthService authService = mock(AuthService.class);
        UUID userId = UUID.randomUUID();
        UserView user = new UserView(userId, "alice", "USER", false, Instant.parse("2026-12-01T00:00:00Z"));
        when(authService.login(anyString(), anyString(), anyString()))
            .thenReturn(new AuthService.LoginResult("raw-token", user));
        AuthController controller = new AuthController(authService);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("127.0.0.1");
        ApiResponse<SessionUserView> response = controller.login(
            new LoginRequest("alice", "password123"), req, new MockHttpServletResponse());

        assertThat(response.data()).isEqualTo(new SessionUserView(userId, "alice", "USER"));
    }
}
