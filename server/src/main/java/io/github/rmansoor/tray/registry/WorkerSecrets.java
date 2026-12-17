package io.github.rmansoor.tray.registry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Per-worker secrets. The secret itself is shown once, in the lease of the registration that created it. A worker may also
 * bring its own secret (16 to 256 characters).
 *
 * <p>Two values come from it. The <b>signing hash</b> is its SHA-256: Tray and the worker derive the key for their signed
 * calls from it, so it must not be in the database, or a copy of the database would be enough to sign. The <b>check
 * value</b> is a hash of that hash. It is what the database has: it tells whether a secret is right, and nothing can be
 * signed with it. Tray gets the signing hash from the secret a worker sends when it registers and with every heartbeat, and
 * keeps it in memory. After a restart Tray can sign calls to a worker once that worker has reported, so within one heartbeat.
 */
@Component
public class WorkerSecrets {

  public static final String HEADER = "X-Tray-Worker-Secret";
  public static final int MIN_LENGTH = 16;
  public static final int MAX_LENGTH = 256;

  /** Marks a check value. Older Trays stored the signing hash itself, as 64 hex digits. */
  private static final String CHECK = "v2:";

  private final SecureRandom random = new SecureRandom();
  /** Worker id -> signing hash, of secrets that proved right since Tray started. */
  private final Map<String, String> signing = new ConcurrentHashMap<>();

  /** What the database keeps for a secret. */
  public String checkValue(String secret) {
    return checkValueOf(hash(secret));
  }

  /** The same from what an older Tray stored; a check value stays as it is. */
  static String checkValueOf(String signingHash) {
    return signingHash.startsWith(CHECK) ? signingHash : CHECK + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(sha256("tray-worker-secret-check-v2\n" + signingHash));
  }

  /** Remembers the secret this worker has just proved, to sign with. */
  void proved(String workerId, String secret) {
    signing.put(workerId, hash(secret));
  }

  /** What to sign this worker's calls with, or null when it hasn't proved its present secret since Tray started. */
  String signingHash(String workerId, String storedCheckValue) {
    String hash = signing.get(workerId);
    return hash != null && storedCheckValue != null && same(checkValueOf(hash), storedCheckValue) ? hash : null;
  }

  private static boolean same(String a, String b) {
    return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] sha256(String s) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this JVM", e);
    }
  }

  /** 32 random bytes, base64url without padding (43 characters). */
  public String generate() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** The signing hash. Never store it. */
  public String hash(String secret) {
    return HexFormat.of().formatHex(sha256(secret));
  }

  /** Constant-time check of a presented secret against the stored check value; false when either is missing. */
  public boolean matches(String presented, String storedCheckValue) {
    return presented != null && storedCheckValue != null && same(checkValue(presented), checkValueOf(storedCheckValue));
  }

  /** True when a worker-chosen secret is an acceptable length. */
  public boolean acceptable(String secret) {
    return secret != null && secret.length() >= MIN_LENGTH && secret.length() <= MAX_LENGTH;
  }
}
