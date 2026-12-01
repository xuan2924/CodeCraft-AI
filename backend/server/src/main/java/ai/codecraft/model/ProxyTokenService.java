package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Stateless HMAC-SHA256 short-lived proxy tokens for container CLI tools (zero DB queries on verify).
 * Real provider API keys never leave the Java process.
 */
@Component
public class ProxyTokenService {
    private final byte[] hmacKey;
    private final Duration ttl;
    private final Clock clock;

    public ProxyTokenService(AppProperties properties, Clock clock) {
        this.clock = clock;
        Duration configuredTtl = properties.proxy() != null && properties.proxy().tokenTtl() != null
            ? properties.proxy().tokenTtl()
            : Duration.ofMinutes(60);
        this.ttl = configuredTtl;
        String configuredSecret = properties.proxy() != null ? properties.proxy().hmacSecret() : null;
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            this.hmacKey = configuredSecret.getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] ephemeral = new byte[32];
            new SecureRandom().nextBytes(ephemeral);
            this.hmacKey = ephemeral;
        }
    }

    public record Claims(UUID userId, UUID exerciseId, UUID modelConfigId, long expiresAtMillis) {}

    public String issue(UUID userId, UUID exerciseId, UUID modelConfigId) {
        long exp = clock.millis() + ttl.toMillis();
        String payload = userId + "|" + exerciseId + "|" + modelConfigId + "|" + exp;
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String sig = sign(encoded);
        return encoded + "." + sig;
    }

    public Claims verify(String token) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Missing proxy token");
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot >= token.length() - 1) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Malformed proxy token");
        }
        String encoded = token.substring(0, dot);
        String sig = token.substring(dot + 1);
        String expected = sign(encoded);
        if (!MessageDigest.isEqual(sig.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid proxy token signature");
        }
        String decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        String[] parts = decoded.split("\\|");
        if (parts.length != 4) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid proxy token payload");
        }
        long exp = Long.parseLong(parts[3]);
        if (clock.millis() > exp) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Proxy token expired");
        }
        return new Claims(UUID.fromString(parts[0]), UUID.fromString(parts[1]), UUID.fromString(parts[2]), exp);
    }

    private String sign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC unavailable", ex);
        }
    }
}
