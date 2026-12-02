package ai.codecraft.exercise;

import ai.codecraft.auth.AuthInterceptor;
import ai.codecraft.auth.AuthModels.UserSession;
import ai.codecraft.auth.AuthService;
import ai.codecraft.common.OriginPolicy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/** Rejects cross-site or unauthenticated WebSocket upgrades before HTTP 101 switching protocols. */
@Component
public class TerminalHandshakeInterceptor implements HandshakeInterceptor {
    private final AuthService authService;
    private final OriginPolicy originPolicy;

    public TerminalHandshakeInterceptor(AuthService authService, OriginPolicy originPolicy) {
        this.authService = authService;
        this.originPolicy = originPolicy;
    }

    @Override
    public boolean beforeHandshake(
        ServerHttpRequest request,
        ServerHttpResponse response,
        WebSocketHandler wsHandler,
        Map<String, Object> attributes
    ) {
        HttpHeaders headers = request.getHeaders();
        String fetchSite = headers.getFirst("Sec-Fetch-Site");
        String origin = headers.getFirst(HttpHeaders.ORIGIN);
        if (!originPolicy.isAllowedBrowserRequest(fetchSite, origin)) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        Optional<UserSession> session = extractSession(request);
        if (session.isEmpty()) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        attributes.put(AuthInterceptor.SESSION_ATTR, session.get());
        return true;
    }

    @Override
    public void afterHandshake(
        ServerHttpRequest request,
        ServerHttpResponse response,
        WebSocketHandler wsHandler,
        Exception exception
    ) {
        // no-op
    }

    private Optional<UserSession> extractSession(ServerHttpRequest request) {
        Optional<UserSession> fromHeader = extractSessionFromHeaders(request.getHeaders().get(HttpHeaders.COOKIE));
        if (fromHeader.isPresent()) {
            return fromHeader;
        }
        if (request instanceof ServletServerHttpRequest servletReq) {
            String token = AuthInterceptor.extractCookie(servletReq.getServletRequest(), AuthInterceptor.SESSION_COOKIE);
            return authService.authenticate(token);
        }
        return Optional.empty();
    }

    private Optional<UserSession> extractSessionFromHeaders(List<String> cookieHeaders) {
        if (cookieHeaders == null) {
            return Optional.empty();
        }
        String prefix = AuthInterceptor.SESSION_COOKIE + "=";
        for (String header : cookieHeaders) {
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith(prefix)) {
                    String raw = trimmed.substring(prefix.length());
                    Optional<UserSession> session = authService.authenticate(raw);
                    if (session.isPresent()) {
                        return session;
                    }
                }
            }
        }
        return Optional.empty();
    }
}
