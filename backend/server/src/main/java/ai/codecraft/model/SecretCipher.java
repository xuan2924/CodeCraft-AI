package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** AES-256-GCM credential cipher bound to owner+config AAD so ciphertexts cannot be swapped across users. */
@Component
public class SecretCipher {
    private static final Logger LOG = LoggerFactory.getLogger(SecretCipher.class);
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int MIN_KEY_LENGTH = 32;
    private static final int MIN_DISTINCT_CHARS = 8;
    private static final Set<String> LOCAL_DEV_PROFILES = Set.of("dev", "local", "test");
    private static final List<String> WEAK_KEY_MARKERS = List.of(
        "codecraft-local-dev-key",
        "changeme",
        "replace-with",
        "placeholder",
        "your-encryption-key",
        "default-secret",
        "insecure"
    );

    private final SecretKeySpec secretKey;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public SecretCipher(AppProperties properties, Environment environment) {
        this(properties, isLocalDevProfile(environment));
    }

    public SecretCipher(AppProperties properties) {
        this(properties, false);
    }

    private SecretCipher(AppProperties properties, boolean localDevProfile) {
        byte[] raw = resolveKeyBytes(properties.encryptionKey(), localDevProfile);
        this.secretKey = new SecretKeySpec(raw, "AES");
    }

    public record Sealed(byte[] ciphertext, byte[] iv) {}

    public Sealed encrypt(String plaintext, String aad) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "API key must not be blank");
        }
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new Sealed(ct, iv);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Failed to encrypt credential", ex);
        }
    }

    public String decrypt(byte[] ciphertext, byte[] iv, String aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Failed to decrypt credential (wrong key or AAD mismatch)", ex);
        }
    }

    public static String mask(String secret) {
        if (secret == null || secret.length() <= 8) {
            return "****";
        }
        return secret.substring(0, 3) + "****" + secret.substring(secret.length() - 4);
    }

    /** Replaces every exact occurrence of {@code secret} so it never reaches logs or client-facing messages. */
    public static String redact(String text, String secret) {
        if (text == null || secret == null || secret.isBlank()) {
            return text;
        }
        return text.replace(secret, mask(secret));
    }

    @Override
    public String toString() {
        return "SecretCipher[AES-256-GCM]";
    }

    private static boolean isLocalDevProfile(Environment environment) {
        if (environment == null) {
            return false;
        }
        String[] active = environment.getActiveProfiles();
        return active.length > 0
            && Arrays.stream(active).allMatch(p -> LOCAL_DEV_PROFILES.contains(p.toLowerCase(Locale.ROOT)));
    }

    private byte[] resolveKeyBytes(String configured, boolean localDevProfile) {
        if (configured != null && !configured.isBlank()) {
            String trimmed = configured.trim();
            if (!localDevProfile && isWeakKey(trimmed)) {
                throw new IllegalStateException(
                    "APP_ENCRYPTION_KEY is too weak for non-dev deployment; set a 64-hex (32-byte) random key");
            }
            if (trimmed.matches("[0-9a-fA-F]{64}")) {
                return HexFormat.of().parseHex(trimmed);
            }
            return sha256(trimmed);
        }
        if (!localDevProfile) {
            throw new IllegalStateException(
                "APP_ENCRYPTION_KEY must be set in non-dev environments (or activate dev/local/test profile)");
        }
        LOG.warn("APP_ENCRYPTION_KEY is unset in local dev profile; using deterministic dev key.");
        return sha256("codecraft-local-dev-key");
    }

    private static boolean isWeakKey(String key) {
        if (key.length() < MIN_KEY_LENGTH) {
            return true;
        }
        if (key.chars().distinct().count() < MIN_DISTINCT_CHARS) {
            return true;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        for (String marker : WEAK_KEY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
