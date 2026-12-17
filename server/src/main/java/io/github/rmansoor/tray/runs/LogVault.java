package io.github.rmansoor.tray.runs;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Compresses and encrypts what Tray keeps of a run (CWDI-250): AES-256-GCM with a new random nonce each time. What is
 * encrypted is tied to its worker, its run and its purpose, so a record copied to another row can't be read there.
 *
 * <p>No key, and no part of one, is ever in a log line or an error; keys are named by an id made from them with HMAC.
 */
@Component
public class LogVault {

  private static final Logger log = LoggerFactory.getLogger(LogVault.class);
  private static final int KEY_BYTES = 32;
  private static final int NONCE_BYTES = 12;
  private static final int TAG_BITS = 128;
  private static final byte VERSION = 1;

  /** Why no logs are kept. */
  public enum Problem { NO_KEY, BAD_KEY }

  public record Sealed(String keyId, byte[] data) {}

  /** The key that encrypted something isn't among those set, or the data was changed. */
  public static final class CantOpen extends RuntimeException {
    CantOpen(String message) {
      super(message, null, false, false);
    }
  }

  private final SecureRandom random = new SecureRandom();
  private final Map<String, SecretKeySpec> keys = new LinkedHashMap<>();
  private final String current;
  private final Problem problem;

  LogVault(RunLogProperties props) {
    List<String> given = new ArrayList<>();
    boolean unreadable = false;
    boolean file = !props.keyFile().isBlank();
    if (!props.key().isBlank()) {
      given.add(props.key());
      given.addAll(props.oldKeys());
      if (file) {
        log.warn("tray.runs.logs.key and tray.runs.logs.key-file are both set; the file isn't used");
      }
    } else if (file) {
      try {
        Files.readAllLines(Path.of(props.keyFile().trim())).stream().map(String::trim).filter(l -> !l.isEmpty())
            .forEach(given::add);
        given.addAll(props.oldKeys());
      } catch (IOException | RuntimeException e) {
        unreadable = true; // its name isn't repeated: somebody may have put the key itself there
        log.error("the file named by tray.runs.logs.key-file can't be read ({}): no run logs are kept",
            e.getClass().getSimpleName());
      }
    }
    String first = null;
    boolean bad = unreadable || file && given.isEmpty();
    for (int i = 0; i < given.size() && !bad; i++) {
      byte[] key = decode(given.get(i));
      if (key != null) {
        String id = idOf(key);
        keys.putIfAbsent(id, new SecretKeySpec(key, "AES"));
        first = i == 0 ? id : first;
      } else if (i == 0) {
        bad = true;
      } else {
        log.error("older run log key number {} isn't 32 bytes in Base64; logs it encrypted can't be read", i);
      }
    }
    if (bad && !unreadable) {
      log.error("the run log key isn't 32 bytes in Base64: no run logs are kept. Make one with: openssl rand -base64 32");
    }
    this.current = bad ? null : first;
    this.problem = bad ? Problem.BAD_KEY : first == null ? Problem.NO_KEY : null;
    if (current != null) {
      log.info("logs of ended runs are kept, encrypted with key {}; {} older key(s) can still be read", current,
          keys.size() - 1);
    } else if (problem == Problem.NO_KEY) {
      log.info("logs of ended runs aren't kept: no key is set (tray.runs.logs.key or tray.runs.logs.key-file)");
    }
  }

  /** Why logs aren't kept, or null when they are. */
  public Problem problem() {
    return problem;
  }

  boolean has(String keyId) {
    return keys.containsKey(keyId);
  }

  Sealed seal(String purpose, String workerId, String carteId, byte[] plain) {
    byte[] nonce = new byte[NONCE_BYTES];
    random.nextBytes(nonce);
    try {
      Cipher c = cipher(Cipher.ENCRYPT_MODE, current, nonce, purpose, workerId, carteId);
      byte[] sealed = c.doFinal(zip(plain));
      return new Sealed(current,
          ByteBuffer.allocate(1 + NONCE_BYTES + sealed.length).put(VERSION).put(nonce).put(sealed).array());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("couldn't encrypt a run log: " + e.getClass().getSimpleName());
    }
  }

  byte[] open(String keyId, String purpose, String workerId, String carteId, byte[] data) {
    if (!keys.containsKey(keyId)) {
      throw new CantOpen("no key " + keyId);
    }
    if (data == null || data.length < 1 + NONCE_BYTES || data[0] != VERSION) {
      throw new CantOpen("not a kept log");
    }
    byte[] nonce = java.util.Arrays.copyOfRange(data, 1, 1 + NONCE_BYTES);
    try {
      Cipher c = cipher(Cipher.DECRYPT_MODE, keyId, nonce, purpose, workerId, carteId);
      return unzip(c.doFinal(data, 1 + NONCE_BYTES, data.length - 1 - NONCE_BYTES));
    } catch (GeneralSecurityException e) {
      throw new CantOpen("changed, or encrypted for something else");
    }
  }

  private Cipher cipher(int mode, String keyId, byte[] nonce, String purpose, String workerId, String carteId)
      throws GeneralSecurityException {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(mode, keys.get(keyId), new GCMParameterSpec(TAG_BITS, nonce));
    c.updateAAD(new byte[] {VERSION});
    for (String part : List.of(purpose, workerId, carteId)) {
      byte[] b = part.getBytes(StandardCharsets.UTF_8);
      c.updateAAD(ByteBuffer.allocate(4).putInt(b.length).array()); // so no two sets of parts look alike
      c.updateAAD(b);
    }
    return c;
  }

  private static byte[] decode(String s) {
    try {
      byte[] b = Base64.getDecoder().decode(s.trim());
      return b.length == KEY_BYTES ? b : null;
    } catch (IllegalArgumentException e) {
      return null; // its message quotes a character of the key
    }
  }

  private static String idOf(byte[] key) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      byte[] h = mac.doFinal("tray run log key id".getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(h, 0, 4);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("no HmacSHA256");
    }
  }

  private static byte[] zip(byte[] plain) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(plain.length / 8 + 64);
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private static byte[] unzip(byte[] zipped) {
    try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(zipped))) {
      return gz.readAllBytes();
    } catch (IOException e) {
      throw new CantOpen("not a kept log");
    }
  }
}
