package ai.codecraft.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Propagates sanitized X-Request-Id traceId into MDC and enforces same-origin CSRF guard on mutating requests. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceAndOriginFilter extends OncePerRequestFilter {
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Pattern SAFE_TRACE_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final OriginPolicy originPolicy;

    public TraceAndOriginFilter(AppProperties properties) {
        this.originPolicy = new OriginPolicy(properties);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
        throws ServletException, IOException {
        String traceId = sanitizeTraceId(req.getHeader("X-Request-Id"));
        MDC.put("traceId", traceId);
        res.setHeader("X-Request-Id", traceId);
        try {
            String method = req.getMethod() == null ? "" : req.getMethod().toUpperCase(Locale.ROOT);
            if (!SAFE_METHODS.contains(method) && !req.getRequestURI().startsWith("/internal/")) {
                if (!originPolicy.isAllowedBrowserRequest(req.getHeader("Sec-Fetch-Site"), req.getHeader("Origin"))) {
                    res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    res.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    res.setContentType("application/json");
                    Map<String, String> payload = new LinkedHashMap<>();
                    payload.put("code", ErrorCode.FORBIDDEN.code());
                    payload.put("message", "Cross-origin mutation rejected");
                    payload.put("traceId", traceId);
                    res.getWriter().write(JSON.writeValueAsString(payload));
                    return;
                }
            }
            chain.doFilter(req, res);
        } finally {
            MDC.remove("traceId");
        }
    }

    private static String sanitizeTraceId(String raw) {
        if (raw != null && SAFE_TRACE_ID.matcher(raw).matches()) {
            return raw;
        }
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
