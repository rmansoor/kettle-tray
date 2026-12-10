package io.github.rmansoor.tray.registry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/**
 * Per-worker secrets. Tray keeps only a SHA-256 hash; the secret itself is shown once, in the lease of the
 * registration that created it. A worker may also bring its own secret (16 to 256 characters).
 */
@Component
public class WorkerSecrets {

  public static final String HEADER = "X-Tray-Worker-Secret";
  public static final int MIN_LENGTH = 16;
  public static final int MAX_LENGTH = 256;

  private final SecureRandom random = new SecureRandom();

  /** 32 random bytes, base64url without padding (43 characters). */
  public String generate() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  public String hash(String secret) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this JVM", e);
    }
  }

  /** Constant-time check of a presented secret against a stored hash; false when either is missing. */
  public boolean matches(String presented, String storedHash) {
    if (presented == null || storedHash == null) {
      return false;
    }
    return MessageDigest.isEqual(
        hash(presented).getBytes(StandardCharsets.US_ASCII), storedHash.getBytes(StandardCharsets.US_ASCII));
  }

  /** True when a worker-chosen secret is an acceptable length. */
  public boolean acceptable(String secret) {
    return secret != null && secret.length() >= MIN_LENGTH && secret.length() <= MAX_LENGTH;
  }
}
