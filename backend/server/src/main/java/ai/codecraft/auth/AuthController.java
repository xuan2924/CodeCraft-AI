package ai.codecraft.auth;

import ai.codecraft.auth.AuthModels.ChangePasswordRequest;
import ai.codecraft.auth.AuthModels.CreateUserRequest;
import ai.codecraft.auth.AuthModels.LoginRequest;
import ai.codecraft.auth.AuthModels.ResetPasswordRequest;
import ai.codecraft.auth.AuthModels.SessionUserView;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthModels.UserView;
import ai.codecraft.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/api/auth/login")
    public ApiResponse<SessionUserView> login(@RequestBody LoginRequest body, HttpServletRequest req, HttpServletResponse res) {
        var result = authService.login(body.username(), body.password(), req.getRemoteAddr());
        ResponseCookie cookie = ResponseCookie.from(AuthInterceptor.SESSION_COOKIE, result.rawToken())
            .httpOnly(true)
            .sameSite("Lax")
            .path("/")
            .maxAge(Duration.ofHours(24))
            .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return ApiResponse.ok(SessionUserView.from(result.user()));
    }

    @PostMapping("/api/auth/logout")
    public ApiResponse<Void> logout(HttpServletRequest req, HttpServletResponse res) {
        UserSession session = AuthInterceptor.current(req);
        authService.logout(session);
        ResponseCookie cleared = ResponseCookie.from(AuthInterceptor.SESSION_COOKIE, "")
            .httpOnly(true)
            .sameSite("Lax")
            .path("/")
            .maxAge(0)
            .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
        return ApiResponse.ok();
    }

    @GetMapping("/api/auth/me")
    public ApiResponse<SessionUserView> me(HttpServletRequest req) {
        UserSession session = AuthInterceptor.current(req);
        return ApiResponse.ok(new SessionUserView(session.userId(), session.username(), session.role()));
    }

    @PostMapping("/api/auth/password")
    public ApiResponse<Void> changePassword(@RequestBody ChangePasswordRequest body, HttpServletRequest req) {
        authService.changePassword(AuthInterceptor.current(req), body.currentPassword(), body.newPassword());
        return ApiResponse.ok();
    }

    @GetMapping("/api/admin/users")
    public ApiResponse<List<UserView>> listUsers(HttpServletRequest req) {
        return ApiResponse.ok(authService.listUsers(AuthInterceptor.current(req)));
    }

    @PostMapping("/api/admin/users")
    public ApiResponse<UserView> createUser(@RequestBody CreateUserRequest body, HttpServletRequest req) {
        return ApiResponse.ok(authService.createUser(AuthInterceptor.current(req), body.username(), body.password(), body.role()));
    }

    @PostMapping("/api/admin/users/{id}/reset-password")
    public ApiResponse<Void> resetPassword(@PathVariable UUID id, @RequestBody ResetPasswordRequest body, HttpServletRequest req) {
        authService.resetPassword(AuthInterceptor.current(req), id, body.newPassword());
        return ApiResponse.ok();
    }

    @PutMapping("/api/admin/users/{id}/disabled")
    public ApiResponse<Void> setDisabled(@PathVariable UUID id, @RequestBody Map<String, Boolean> body, HttpServletRequest req) {
        authService.setDisabled(AuthInterceptor.current(req), id, Boolean.TRUE.equals(body.get("disabled")));
        return ApiResponse.ok();
    }
}
