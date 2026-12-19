package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.api.Dtos.RunKey;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * Checks the two public keys a worker registers for server runs: one to receive packages ({@code use} "enc"), one to
 * sign its claims ("sig"). Each is a P-256 JWK with its thumbprint (RFC 7638) as {@code kid}. The same rules as the
 * server's: no private part, no other curve, no wrong kid, and two different keys.
 */
public final class RunKeys {

  /** The two checked keys and the fingerprint an administrator compares with the worker's log. */
  public record Pair(RunKey enc, RunKey sig, String fingerprint) {
    public List<RunKey> both() {
      return List.of(enc, sig);
    }
  }

  // P-256 (FIPS 186-4, D.1.2.3): y^2 = x^3 - 3x + B mod P.
  private static final BigInteger P =
      new BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16);
  private static final BigInteger B =
      new BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16);

  private RunKeys() {}

  /** Null when the worker offers no keys. */
  public static Pair check(List<RunKey> keys) {
    if (keys == null || keys.isEmpty()) {
      return null;
    }
    if (keys.size() != 2) {
      throw invalid("runKeys must hold two keys, one with use \"enc\" and one with use \"sig\".");
    }
    RunKey enc = null;
    RunKey sig = null;
    for (RunKey k : keys) {
      RunKey checked = one(k);
      if ("enc".equals(k.use()) && enc == null) {
        enc = checked;
      } else if ("sig".equals(k.use()) && sig == null) {
        sig = checked;
      } else {
        throw invalid("runKeys must hold two keys, one with use \"enc\" and one with use \"sig\".");
      }
    }
    if (enc.kid().equals(sig.kid())) {
      throw invalid("runKeys: the \"enc\" and \"sig\" keys must be two different keys.");
    }
    return new Pair(enc, sig, fingerprint(enc.kid(), sig.kid()));
  }

  /**
   * What the worker writes in its log and an administrator compares before approving: SHA-256 of both kids, the
   * first 128 bits as 8 groups of 4 hex digits.
   */
  public static String fingerprint(String encKid, String sigKid) {
    String hex = HexFormat.of().formatHex(sha256("helix-worker-keys:" + encKid + ":" + sigKid)).substring(0, 32);
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < hex.length(); i += 4) {
      b.append(i == 0 ? "" : " ").append(hex, i, i + 4);
    }
    return b.toString();
  }

  private static RunKey one(RunKey k) {
    if (k == null) {
      throw invalid("runKeys holds an empty key.");
    }
    if (k.d() != null) {
      throw invalid("runKeys holds a private key part; send only the public keys.");
    }
    if (!"EC".equals(k.kty()) || !"P-256".equals(k.crv())) {
      throw invalid("runKeys must be EC keys on P-256.");
    }
    BigInteger x = coordinate(k.x());
    BigInteger y = coordinate(k.y());
    BigInteger right = x.multiply(x).subtract(BigInteger.valueOf(3)).multiply(x).add(B).mod(P);
    if (!y.multiply(y).mod(P).equals(right)) {
      throw invalid("runKeys holds a key that isn't a point on P-256.");
    }
    String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + k.x() + "\",\"y\":\"" + k.y() + "\"}";
    String id = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(canonical));
    if (!id.equals(k.kid())) {
      throw invalid("runKeys holds a key whose kid isn't its thumbprint (RFC 7638).");
    }
    return new RunKey("EC", "P-256", k.x(), k.y(), k.use(), id, null);
  }

  private static BigInteger coordinate(String s) {
    byte[] bytes;
    try {
      bytes = s == null ? new byte[0] : Base64.getUrlDecoder().decode(s);
    } catch (IllegalArgumentException e) {
      throw invalid("runKeys holds a coordinate that isn't base64url.");
    }
    BigInteger n = new BigInteger(1, bytes);
    // One way to write each key only, or one key could have two ids.
    if (bytes.length != 32 || n.compareTo(P) >= 0
        || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(s)) {
      throw invalid("runKeys holds a coordinate that isn't 32 bytes in unpadded base64url.");
    }
    return n;
  }

  private static byte[] sha256(String s) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ApiException invalid(String why) {
    return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", why);
  }
}
