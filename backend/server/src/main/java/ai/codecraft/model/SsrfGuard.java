package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import java.net.InetAddress;
import java.net.URI;
import org.springframework.stereotype.Component;

/** Validates user-supplied model endpoints against SSRF; allows localhost/private only when explicitly enabled. */
@Component
public class SsrfGuard {
    private final boolean allowLocal;

    public SsrfGuard(AppProperties properties) {
        this.allowLocal = properties.allowLocalModelUrls();
    }

    public URI validateBaseUrl(String rawUrl) {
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
        String host = uri.getHost();
        if (scheme == null || host == null || host.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl must contain scheme and host");
        }
        if ("http".equalsIgnoreCase(scheme)) {
            if (!allowLocal) {
                throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Only https:// model endpoints are allowed");
            }
        } else if (!"https".equalsIgnoreCase(scheme)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Unsupported baseUrl scheme");
        }
        if (uri.getUserInfo() != null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl must not include userinfo");
        }
        if (!allowLocal) {
            checkHostNotPrivate(host);
        }
        return uri;
    }

    private void checkHostNotPrivate(String host) {
        String lower = host.toLowerCase();
        if ("localhost".equals(lower) || lower.endsWith(".local") || lower.endsWith(".internal")) {
            throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Private/local model host blocked by SSRF guard");
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            for (InetAddress addr : addrs) {
                if (addr.isAnyLocalAddress()
                    || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress()
                    || addr.isMulticastAddress()
                    || isCarrierGradeNat(addr)) {
                    throw new BusinessException(ErrorCode.SSRF_BLOCKED, "Resolved IP is in a private or metadata range");
                }
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Unable to resolve model host: " + host);
        }
    }

    private boolean isCarrierGradeNat(InetAddress addr) {
        byte[] b = addr.getAddress();
        return b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xFF) >= 64 && (b[1] & 0xFF) <= 127;
    }
}
