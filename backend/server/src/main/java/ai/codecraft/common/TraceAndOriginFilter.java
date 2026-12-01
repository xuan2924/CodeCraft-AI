package ai.codecraft.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Propagates X-Request-Id traceId into MDC and enforces same-origin CSRF guard on mutating requests. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceAndOriginFilter extends OncePerRequestFilter {
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private final String allowedOrigin;

    public TraceAndOriginFilter(AppProperties properties) {
        String configured = properties.publicOrigin();
        this.allowedOrigin = configured == null || configured.isBlank()
            ? "http://localhost:5173"
            : configured.replaceAll("/+$", "");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
        throws ServletException, IOException {
        String traceId = req.getHeader("X-Request-Id");
        if (traceId == null || traceId.isBlank() || traceId.length() > 64) {
            traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        MDC.put("traceId", traceId);
        res.setHeader("X-Request-Id", traceId);
        try {
            if (!SAFE_METHODS.contains(req.getMethod()) && !req.getRequestURI().startsWith("/internal/")) {
                if (!isAllowedBrowserOrigin(req)) {
                    res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    res.setContentType("application/json");
                    res.getWriter().write("{\"code\":\"FORBIDDEN\",\"message\":\"Cross-origin mutation rejected\",\"traceId\":\""
                        + traceId + "\"}");
                    return;
                }
            }
            chain.doFilter(req, res);
        } finally {
            MDC.remove("traceId");
        }
    }

    private boolean isAllowedBrowserOrigin(HttpServletRequest req) {
        String fetchSite = req.getHeader("Sec-Fetch-Site");
        if (fetchSite != null && !fetchSite.equalsIgnoreCase("same-origin")
            && !fetchSite.equalsIgnoreCase("same-site") && !fetchSite.equalsIgnoreCase("none")) {
            return false;
        }
        String origin = req.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return true;
        }
        String normalized = origin.replaceAll("/+$", "");
        if (normalized.equalsIgnoreCase(allowedOrigin)) {
            return true;
        }
        try {
            URI uri = URI.create(normalized);
            String host = uri.getHost();
            return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
        } catch (Exception ex) {
            return false;
        }
    }
}
