package ai.codecraft.auth;

import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/** Stateless O(1) Redis session authentication interceptor (zero PG queries per request). */
@Component
public class AuthInterceptor implements HandlerInterceptor {
    public static final String SESSION_COOKIE = "cc_session";
    public static final String SESSION_ATTR = "cc.userSession";

    private final AuthService authService;

    public AuthInterceptor(AuthService authService) {
        this.authService = authService;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        String path = req.getRequestURI();
        if (path.startsWith("/api/auth/login")
            || path.startsWith("/api/health")
            || path.startsWith("/internal/")) {
            return true;
        }
        String token = extractCookie(req, SESSION_COOKIE);
        UserSession session = authService.authenticate(token)
            .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "Authentication required"));
        if (isAdminPath(path)) {
            AuthService.requireAdmin(session);
        }
        req.setAttribute(SESSION_ATTR, session);
        return true;
    }

    private static boolean isAdminPath(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.replaceAll("/{2,}", "/");
        return normalized.equals("/api/admin")
            || normalized.startsWith("/api/admin/")
            || normalized.startsWith("/api/admin;");
    }

    public static UserSession current(HttpServletRequest req) {
        UserSession session = (UserSession) req.getAttribute(SESSION_ATTR);
        if (session == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Authentication required");
        }
        return session;
    }

    public static String extractCookie(HttpServletRequest req, String name) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }
}
