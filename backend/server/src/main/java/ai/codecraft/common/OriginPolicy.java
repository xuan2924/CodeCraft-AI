package ai.codecraft.common;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Canonical origin allowlist and Fetch-Metadata guard shared by HTTP mutations and WebSocket handshakes. */
@Component
public class OriginPolicy {
    private static final String DEFAULT_ORIGIN = "http://localhost:5173";
    private final Set<String> allowedOrigins;

    public OriginPolicy(AppProperties properties) {
        String configured = properties == null ? null : properties.publicOrigin();
        Set<String> origins = new LinkedHashSet<>();
        if (configured != null && !configured.isBlank()) {
            for (String entry : configured.split(",")) {
                addOriginWithLoopbackAlias(origins, entry);
            }
        }
        if (origins.isEmpty()) {
            addOriginWithLoopbackAlias(origins, DEFAULT_ORIGIN);
        }
        this.allowedOrigins = Collections.unmodifiableSet(origins);
    }

    public Set<String> allowedOrigins() {
        return allowedOrigins;
    }

    public boolean isAllowedOrigin(String rawOrigin) {
        String normalized = normalizeOrigin(rawOrigin);
        return normalized != null && allowedOrigins.contains(normalized);
    }

    public boolean isAllowedBrowserRequest(String fetchSite, String origin) {
        if (fetchSite != null) {
            String normalizedSite = fetchSite.trim().toLowerCase(Locale.ROOT);
            if ("same-site".equals(normalizedSite)) {
                return isAllowedOrigin(origin);
            }
            if (!"same-origin".equals(normalizedSite) && !"none".equals(normalizedSite)) {
                return false;
            }
        }
        if (origin != null) {
            return isAllowedOrigin(origin);
        }
        return true;
    }

    private static void addOriginWithLoopbackAlias(Set<String> target, String raw) {
        String normalized = normalizeOrigin(raw);
        if (normalized == null) {
            return;
        }
        target.add(normalized);
        URI uri = URI.create(normalized);
        String host = uri.getHost();
        if ("localhost".equals(host)) {
            target.add(formatOrigin(uri.getScheme(), "127.0.0.1", effectivePort(uri)));
        } else if ("127.0.0.1".equals(host)) {
            target.add(formatOrigin(uri.getScheme(), "localhost", effectivePort(uri)));
        }
    }

    public static String normalizeOrigin(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return null;
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
                return null;
            }
            if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return null;
            }
            String path = uri.getRawPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            int port = effectivePort(uri);
            if (port < 1 || port > 65535) {
                return null;
            }
            return formatOrigin(lowerScheme, host.toLowerCase(Locale.ROOT), port);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static int effectivePort(URI uri) {
        int port = uri.getPort();
        if (port != -1) {
            return port;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String formatOrigin(String scheme, String host, int port) {
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }
}
