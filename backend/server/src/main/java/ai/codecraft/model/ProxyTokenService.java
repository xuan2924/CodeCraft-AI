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
    public static final String BRIDGE_EXERCISE_HEADER = "X-Proxy-Exercise-Id";
    public static final String BRIDGE_SIGNATURE_HEADER = "X-Proxy-Bridge-Sig";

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
        if (dot <= 0 || dot >= token.length() - 1 || token.indexOf('.', dot + 1) >= 0) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Malformed proxy token");
        }
        String encoded = token.substring(0, dot);
        String sig = token.substring(dot + 1);
        String expected = sign(encoded);
        if (!MessageDigest.isEqual(sig.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid proxy token signature");
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid proxy token encoding");
        }
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 4) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid proxy token payload");
        }
        try {
            long exp = Long.parseLong(parts[3]);
            if (clock.millis() > exp) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "Proxy token expired");
            }
            return new Claims(
                parseStrictUuid(parts[0]),
                parseStrictUuid(parts[1]),
                parseStrictUuid(parts[2]),
                exp
            );
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid proxy token payload");
        }
    }

    private static UUID parseStrictUuid(String raw) {
        if (raw == null || raw.length() != 36) {
            throw new IllegalArgumentException("Non-canonical UUID");
        }
        return UUID.fromString(raw);
    }

    /** Computes base64url HMAC-SHA256 signature binding a Go ProxyBridge UDS exerciseId using rpcKey. */
    public static String signBridgeExercise(String exerciseId, String rpcKey) {
        return hmacSha256Base64Url(rpcKey.getBytes(StandardCharsets.UTF_8), exerciseId);
    }

    /** Verifies Go ProxyBridge exercise binding signature when rpcKey is configured. */
    public static boolean verifyBridgeExercise(String exerciseId, String providedSignature, String rpcKey) {
        if (rpcKey == null || rpcKey.isBlank()) {
            return true;
        }
        if (exerciseId == null || exerciseId.isBlank() || providedSignature == null || providedSignature.isBlank()) {
            return false;
        }
        String expected = signBridgeExercise(exerciseId, rpcKey);
        return MessageDigest.isEqual(
            providedSignature.getBytes(StandardCharsets.UTF_8),
            expected.getBytes(StandardCharsets.UTF_8)
        );
    }

    private String sign(String data) {
        return hmacSha256Base64Url(hmacKey, data);
    }

    private static String hmacSha256Base64Url(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC unavailable", ex);
        }
    }
}
