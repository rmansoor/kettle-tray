package io.github.rmansoor.tray.history;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Which runs count as the same pipeline (CWDI-333). With a stable id from the repository ({@code source.id}) the key is
 * kind, repository and id, so renaming or moving the file keeps its history; without one it is kind, source type,
 * repository and path. Stored as a SHA-256 hex digest, so a 1,024-character path still makes a short key.
 */
public final class PipelineKey {

  private PipelineKey() {}

  public static String of(String kind, String sourceType, String repository, String path, String sourceId) {
    String text = sourceId != null && !sourceId.isBlank()
        ? String.join("\n", "id", kind, nz(repository), sourceId)
        : String.join("\n", "path", kind, sourceType, nz(repository), path);
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this Java", e);
    }
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }
}
