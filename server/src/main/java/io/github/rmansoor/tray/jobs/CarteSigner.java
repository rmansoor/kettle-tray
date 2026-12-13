package io.github.rmansoor.tray.jobs;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs Tray's calls to a worker's Carte with the worker's own secret (CWDI-217), so Tray needs no Carte login. Tray
 * keeps only the secret's SHA-256 hash; the worker can compute the same hash, so both derive one key:
 * {@code HMAC-SHA256(key = hex(SHA-256(secret)), "tray-dispatch-v1")}. The header is
 * <pre>X-Tray-Signature: v1 t=&lt;unix seconds&gt;,n=&lt;nonce&gt;,s=&lt;base64url HMAC-SHA256&gt;</pre>
 * over {@code "v1\n" + METHOD + "\n" + path?query + "\n" + t + "\n" + n + "\n" + hex(SHA-256(body))}. The worker's
 * Tray plugin (TraySignature) accepts it for 60 s either side of its clock, once.
 */
public final class CarteSigner {

  public static final String HEADER = "X-Tray-Signature";
  private static final SecureRandom RANDOM = new SecureRandom();

  private CarteSigner() {
  }

  /** The signing key from the stored hash of the worker's secret (hex, as WorkerSecrets stores it). */
  public static byte[] key(String secretHashHex) {
    return hmac(secretHashHex.getBytes(StandardCharsets.US_ASCII), "tray-dispatch-v1".getBytes(StandardCharsets.US_ASCII));
  }

  /** The header value for this request, now, with a fresh nonce. */
  public static String sign(String secretHashHex, String method, String pathAndQuery, byte[] body, long nowSeconds) {
    byte[] n = new byte[18];
    RANDOM.nextBytes(n);
    return sign(key(secretHashHex), method, pathAndQuery, body, nowSeconds,
        Base64.getUrlEncoder().withoutPadding().encodeToString(n));
  }

  /** The header for a given time and nonce; also what {@code PushSignatures} recomputes to check a worker's push. */
  public static String sign(byte[] key, String method, String pathAndQuery, byte[] body, long t, String nonce) {
    String payload = "v1\n" + method + "\n" + pathAndQuery + "\n" + t + "\n" + nonce + "\n"
        + HexFormat.of().formatHex(sha256(body == null ? new byte[0] : body));
    return "v1 t=" + t + ",n=" + nonce + ",s="
        + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(key, payload.getBytes(StandardCharsets.UTF_8)));
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] hmac(byte[] key, byte[] data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
