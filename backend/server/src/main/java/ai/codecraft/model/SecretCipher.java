package ai.codecraft.model;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** AES-256-GCM credential cipher bound to owner+config AAD so ciphertexts cannot be swapped across users. */
@Component
public class SecretCipher {
    private static final Logger LOG = LoggerFactory.getLogger(SecretCipher.class);
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;

    private final SecretKeySpec secretKey;
    private final SecureRandom random = new SecureRandom();

    public SecretCipher(AppProperties properties) {
        byte[] raw = resolveKeyBytes(properties.encryptionKey());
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
        if (secret == null || secret.length() <= 6) {
            return "****";
        }
        return secret.substring(0, 3) + "****" + secret.substring(secret.length() - 4);
    }

    private byte[] resolveKeyBytes(String configured) {
        if (configured != null && !configured.isBlank()) {
            String trimmed = configured.trim();
            if (trimmed.matches("[0-9a-fA-F]{64}")) {
                return HexFormat.of().parseHex(trimmed);
            }
            try {
                return MessageDigest.getInstance("SHA-256").digest(trimmed.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        LOG.warn("APP_ENCRYPTION_KEY is unset; using deterministic dev key. Set a 64-hex key in .env for real deployments.");
        try {
            return MessageDigest.getInstance("SHA-256").digest("codecraft-local-dev-key".getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
