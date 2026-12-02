package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Validates user-supplied model endpoints against SSRF and pins resolved IPs to prevent DNS rebinding TOCTOU.
 * Even when {@code allowLocalModelUrls} is enabled, cloud metadata, link-local, unspecified, and IPv6 ULA ranges
 * remain strictly blocked; only explicit loopback and local Ollama/Docker bridge targets are allowed.
 */
@Component
public class SsrfGuard {
    private static final Set<String> METADATA_HOSTS = Set.of(
        "metadata.google.internal",
        "metadata.goog",
        "metadata",
        "instance-data",
        "instance-data.ec2.internal"
    );
    private static final Set<String> EXPLICIT_OLLAMA_HOSTS = Set.of(
        "ollama",
        "host.docker.internal"
    );

    private final boolean allowLocal;
    private final DnsResolver dnsResolver;

    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public record ValidatedEndpoint(URI uri, List<InetAddress> resolvedAddresses) {
        public ValidatedEndpoint {
            Objects.requireNonNull(uri, "uri must not be null");
            resolvedAddresses = List.copyOf(Objects.requireNonNull(resolvedAddresses, "resolvedAddresses must not be null"));
            if (resolvedAddresses.isEmpty()) {
                throw new IllegalArgumentException("resolvedAddresses must not be empty");
            }
        }

        public InetAddress pinnedAddress() {
            return resolvedAddresses.getFirst();
        }

        public String originalHost() {
            return normalizeHost(uri.getHost());
        }

        public int effectivePort() {
            return effectivePortOf(uri);
        }

        public URI pinnedUriFor(URI targetUri) {
            assertMatchesEndpoint(targetUri);
            String literal = formatHostLiteral(pinnedAddress());
            int port = targetUri.getPort();
            String authority = port > 0 ? literal + ":" + port : literal;
            String path = targetUri.getRawPath() == null ? "" : targetUri.getRawPath();
            String query = targetUri.getRawQuery() == null ? "" : "?" + targetUri.getRawQuery();
            return URI.create(targetUri.getScheme() + "://" + authority + path + query);
        }

        public void assertMatchesEndpoint(URI targetUri) {
            if (targetUri == null
                || targetUri.getScheme() == null
                || targetUri.getHost() == null
                || targetUri.getUserInfo() != null
                || !uri.getScheme().equalsIgnoreCase(targetUri.getScheme())
                || !originalHost().equalsIgnoreCase(normalizeHost(targetUri.getHost()))
                || effectivePort() != effectivePortOf(targetUri)) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Target URI does not match validated endpoint");
            }
        }
    }

    @Autowired
    public SsrfGuard(AppProperties properties) {
        this(properties, InetAddress::getAllByName);
    }

    public SsrfGuard(AppProperties properties, DnsResolver dnsResolver) {
        this.allowLocal = properties.allowLocalModelUrls();
        this.dnsResolver = Objects.requireNonNull(dnsResolver, "dnsResolver must not be null");
    }

    public URI validateBaseUrl(String rawUrl) {
        return validateAndResolve(rawUrl).uri();
    }

    public ValidatedEndpoint validateAndResolve(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl is required");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid baseUrl syntax");
        }
        String scheme = uri.getScheme();
        String rawHost = uri.getHost();
        if (scheme == null || rawHost == null || rawHost.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl must contain scheme and host");
        }
        if (uri.getUserInfo() != null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl must not include userinfo");
        }
        boolean isHttp = "http".equalsIgnoreCase(scheme);
        boolean isHttps = "https".equalsIgnoreCase(scheme);
        if (!isHttp && !isHttps) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Unsupported baseUrl scheme");
        }
        if (rawHost.contains("%")) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv6 zone identifiers are blocked by SSRF guard");
        }

        String host = normalizeHost(rawHost);
        if (host.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl host is empty");
        }
        if (METADATA_HOSTS.contains(host)) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Cloud metadata host blocked by SSRF guard");
        }

        boolean explicitLoopbackHost = isExplicitLoopbackHost(host);
        boolean explicitOllamaHost = EXPLICIT_OLLAMA_HOSTS.contains(host);
        boolean allowExplicitLoopback = allowLocal && (explicitLoopbackHost || explicitOllamaHost);
        boolean allowExplicitPrivate = allowLocal && explicitOllamaHost;

        if (isHttp && !allowExplicitLoopback) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Only https:// model endpoints are allowed");
        }

        if (!allowExplicitLoopback
            && ("localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal"))) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Private/local model host blocked by SSRF guard");
        }

        InetAddress[] addrs = resolveHost(host);
        for (InetAddress addr : addrs) {
            validateAddress(addr, allowExplicitLoopback, allowExplicitPrivate);
        }
        return new ValidatedEndpoint(uri, List.of(addrs));
    }

    /**
     * Opens an HTTP/HTTPS connection pinned strictly to the pre-validated IP address in {@code endpoint},
     * bypassing proxy/redirects and preventing DNS rebinding TOCTOU between validation and TCP connect.
     */
    public HttpURLConnection openPinnedConnection(
        ValidatedEndpoint endpoint,
        URI targetUri,
        Duration connectTimeout,
        Duration readTimeout
    ) throws IOException {
        Objects.requireNonNull(endpoint, "endpoint must not be null");
        endpoint.assertMatchesEndpoint(targetUri);
        int connectMs = toTimeoutMillis(connectTimeout, 15_000);
        int readMs = toTimeoutMillis(readTimeout, 120_000);
        if ("https".equalsIgnoreCase(targetUri.getScheme())) {
            HttpsURLConnection conn = (HttpsURLConnection) targetUri.toURL().openConnection(Proxy.NO_PROXY);
            conn.setSSLSocketFactory(new PinnedSslSocketFactory(endpoint.originalHost(), endpoint.pinnedAddress()));
            configureConnection(conn, connectMs, readMs);
            return conn;
        }
        URI pinnedUri = endpoint.pinnedUriFor(targetUri);
        HttpURLConnection conn = (HttpURLConnection) pinnedUri.toURL().openConnection(Proxy.NO_PROXY);
        configureConnection(conn, connectMs, readMs);
        return conn;
    }

    private static void configureConnection(HttpURLConnection conn, int connectMs, int readMs) {
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setUseCaches(false);
    }

    private static int toTimeoutMillis(Duration timeout, int defaultMs) {
        if (timeout == null) {
            return defaultMs;
        }
        long ms = timeout.toMillis();
        if (ms <= 0) {
            return 1;
        }
        return (int) Math.min(Integer.MAX_VALUE, ms);
    }

    private InetAddress[] resolveHost(String host) {
        try {
            InetAddress[] addrs = dnsResolver.resolve(host);
            if (addrs == null || addrs.length == 0) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "Unable to resolve model host: " + host);
            }
            return addrs;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Unable to resolve model host: " + host);
        }
    }

    private void validateAddress(InetAddress addr, boolean allowExplicitLoopback, boolean allowExplicitPrivate) {
        if (addr == null) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Null resolved address blocked");
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            validateIpv4Bytes(b, allowExplicitLoopback, allowExplicitPrivate);
            return;
        }
        if (b.length == 16) {
            validateIpv6Bytes(b, allowExplicitLoopback);
            return;
        }
        throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Unsupported IP address length");
    }

    private void validateIpv4Bytes(byte[] b, boolean allowLoopback, boolean allowPrivate) {
        if (isAlwaysBlockedIpv4(b)) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Resolved IP is in a blocked metadata, link-local, or reserved range");
        }
        if (isLoopbackIpv4(b)) {
            if (!allowLoopback) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Loopback IP blocked by SSRF guard");
            }
            return;
        }
        if (isPrivateIpv4(b)) {
            if (!allowPrivate) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Private network IP blocked by SSRF guard");
            }
        }
    }

    private void validateIpv6Bytes(byte[] b, boolean allowLoopback) {
        if (isAllZero(b, 0, 16)) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Unspecified IPv6 address blocked by SSRF guard");
        }
        if (isIpv6Loopback(b)) {
            if (!allowLoopback) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv6 loopback blocked by SSRF guard");
            }
            return;
        }
        // IPv4-mapped IPv6 ::ffff:0:0/96
        if (isAllZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            byte[] embedded = new byte[]{b[12], b[13], b[14], b[15]};
            if (isAlwaysBlockedIpv4(embedded) || isLoopbackIpv4(embedded) || isPrivateIpv4(embedded)) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv4-mapped IPv6 private/metadata address blocked");
            }
            return;
        }
        // Deprecated IPv4-compatible IPv6 ::/96
        if (isAllZero(b, 0, 12)) {
            byte[] embedded = new byte[]{b[12], b[13], b[14], b[15]};
            if (isAlwaysBlockedIpv4(embedded) || isLoopbackIpv4(embedded) || isPrivateIpv4(embedded)) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv4-compatible IPv6 private/metadata address blocked");
            }
            return;
        }
        // NAT64 well-known prefix 64:ff9b::/96
        if ((b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64
            && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
            && isAllZero(b, 4, 8)) {
            byte[] embedded = new byte[]{b[12], b[13], b[14], b[15]};
            if (isAlwaysBlockedIpv4(embedded) || isLoopbackIpv4(embedded) || isPrivateIpv4(embedded)) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "NAT64 embedded private/metadata address blocked");
            }
            return;
        }
        // NAT64 local-use prefix 64:ff9b:1::/48
        if ((b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64
            && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
            && (b[4] & 0xFF) == 0x00 && (b[5] & 0xFF) == 0x01) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "NAT64 local-use IPv6 range blocked");
        }
        // 6to4 prefix 2002::/16 (embedded IPv4 in bytes 2..5)
        if ((b[0] & 0xFF) == 0x20 && (b[1] & 0xFF) == 0x02) {
            byte[] embedded = new byte[]{b[2], b[3], b[4], b[5]};
            if (isAlwaysBlockedIpv4(embedded) || isLoopbackIpv4(embedded) || isPrivateIpv4(embedded)) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "6to4 embedded private/metadata address blocked");
            }
            return;
        }

        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;
        // IPv6 ULA fc00::/7 (includes AWS IPv6 IMDS fd00:ec2::254)
        if ((b0 & 0xFE) == 0xFC) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv6 ULA / metadata address blocked by SSRF guard");
        }
        // Link-local fe80::/10 and deprecated site-local fec0::/10
        if (b0 == 0xFE && ((b1 & 0xC0) == 0x80 || (b1 & 0xC0) == 0xC0)) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv6 link-local or site-local address blocked");
        }
        // Multicast ff00::/8
        if (b0 == 0xFF) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv6 multicast address blocked");
        }
        // Discard-only 100::/64
        if (b0 == 0x01 && b1 == 0x00 && isAllZero(b, 2, 6)) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "IPv6 discard-only address blocked");
        }
        // Documentation 2001:db8::/32 and Teredo 2001::/32
        if (b0 == 0x20 && b1 == 0x01 && ((b2 == 0x0D && b3 == 0xB8) || (b2 == 0x00 && b3 == 0x00))) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Reserved IPv6 range blocked");
        }
    }

    private static boolean isAlwaysBlockedIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        // 0.0.0.0/8 (unspecified / this network)
        if (b0 == 0) {
            return true;
        }
        // 169.254.0.0/16 (link-local & AWS/GCP/Azure metadata 169.254.169.254)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 100.64.0.0/10 (CGNAT & Alibaba Cloud metadata 100.100.100.200)
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return true;
        }
        // 192.0.0.0/24, 192.0.2.0/24, 198.18.0.0/15, 198.51.100.0/24, 203.0.113.0/24
        if ((b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2))
            || (b0 == 198 && (b1 == 18 || b1 == 19))
            || (b0 == 198 && b1 == 51 && b2 == 100)
            || (b0 == 203 && b1 == 0 && b2 == 113)) {
            return true;
        }
        // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved/broadcast
        return b0 >= 224;
    }

    private static boolean isLoopbackIpv4(byte[] b) {
        return (b[0] & 0xFF) == 127;
    }

    private static boolean isPrivateIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        return b0 == 10
            || (b0 == 172 && b1 >= 16 && b1 <= 31)
            || (b0 == 192 && b1 == 168);
    }

    private static boolean isIpv6Loopback(byte[] b) {
        return isAllZero(b, 0, 15) && (b[15] & 0xFF) == 1;
    }

    private static boolean isAllZero(byte[] b, int offset, int len) {
        for (int i = offset; i < offset + len; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isExplicitLoopbackHost(String host) {
        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            return true;
        }
        if ("::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host)) {
            return true;
        }
        return isDottedLoopbackIpv4(host);
    }

    private static boolean isDottedLoopbackIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.startsWith("0"))) {
                return false;
            }
            for (int c = 0; c < part.length(); c++) {
                if (!Character.isDigit(part.charAt(c))) {
                    return false;
                }
            }
            int val = Integer.parseInt(part);
            if (val < 0 || val > 255) {
                return false;
            }
            if (i == 0 && val != 127) {
                return false;
            }
        }
        return true;
    }

    static String normalizeHost(String rawHost) {
        if (rawHost == null) {
            return "";
        }
        String h = rawHost.trim();
        if (h.startsWith("[") && h.endsWith("]") && h.length() >= 2) {
            h = h.substring(1, h.length() - 1);
        }
        h = h.toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    static int effectivePortOf(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static String formatHostLiteral(InetAddress address) {
        String hostAddr = address.getHostAddress();
        int pct = hostAddr.indexOf('%');
        if (pct >= 0) {
            hostAddr = hostAddr.substring(0, pct);
        }
        return address instanceof Inet6Address ? "[" + hostAddr + "]" : hostAddr;
    }
}
