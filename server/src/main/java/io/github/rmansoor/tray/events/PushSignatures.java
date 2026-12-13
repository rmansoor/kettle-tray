package io.github.rmansoor.tray.events;

import io.github.rmansoor.tray.jobs.CarteSigner;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Checks the signature on a worker's event push (CWDI-209). It is the same scheme Tray uses on its own calls to a
 * worker (CWDI-217, {@link CarteSigner}), the other way round: the worker signs with the key derived from its secret,
 * and Tray, which keeps only the secret's SHA-256 hash, derives the same key from that hash. So the secret never
 * travels with a push, the body can't be changed in transit, and a captured push can't be replayed: a signature is
 * good for {@link #WINDOW_SECONDS} either side of Tray's clock, and each nonce is accepted once.
 *
 * <p>The nonce cache is in this Tray's memory. With several Tray instances behind one address, a push replayed to
 * another instance inside the window would be accepted there once.
 */
@Component
public class PushSignatures {

  public static final String HEADER = CarteSigner.HEADER;
  public static final long WINDOW_SECONDS = 60;
  private static final Pattern FORMAT = Pattern.compile("^v1 t=(\\d{1,12}),n=([A-Za-z0-9_-]{16,64}),s=([A-Za-z0-9_-]{43})$");
  private static final int MAX_NONCES = 100_000;

  private final Clock clock;
  /** Nonces seen inside the window, oldest first. */
  private final Map<String, Long> seen = new LinkedHashMap<>();

  public PushSignatures(Clock clock) {
    this.clock = clock;
  }

  /**
   * Null when {@code header} is a fresh, unused signature of this request by the holder of the secret whose hash is
   * {@code secretHash}; otherwise why not. Never says which part of a well-formed signature was wrong.
   */
  public String verify(String header, String secretHash, String method, String pathAndQuery, byte[] body) {
    if (header == null || header.isBlank()) {
      return "an event push must carry the worker's " + HEADER + " header";
    }
    if (secretHash == null) {
      return "this worker has no secret, so its pushes can't be checked; it must register again";
    }
    Matcher m = FORMAT.matcher(header.trim());
    if (!m.matches()) {
      return "the " + HEADER + " header is malformed";
    }
    long now = clock.instant().getEpochSecond();
    long t = Long.parseLong(m.group(1));
    if (Math.abs(now - t) > WINDOW_SECONDS) {
      return "the signature is outside the " + WINDOW_SECONDS + " s window (check both clocks)";
    }
    String expected = CarteSigner.sign(CarteSigner.key(secretHash), method, pathAndQuery, body, t, m.group(2));
    if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), header.trim().getBytes(StandardCharsets.US_ASCII))) {
      return "the signature doesn't match";
    }
    synchronized (seen) {
      for (Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator(); it.hasNext(); ) {
        Map.Entry<String, Long> e = it.next();
        if (e.getValue() < now - 2 * WINDOW_SECONDS || seen.size() > MAX_NONCES) {
          it.remove();
        } else {
          break;
        }
      }
      if (seen.putIfAbsent(m.group(2), now) != null) {
        return "this signed push was already used";
      }
    }
    return null;
  }
}
