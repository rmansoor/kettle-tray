package io.github.rmansoor.tray.plugins;

import io.github.rmansoor.tray.config.PluginSyncProperties;
import io.github.rmansoor.tray.registry.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Plugin packages an admin uploads to Tray (CWDI-366), for workers to download when their wanted set asks for them.
 * Kept by SHA-256 in {@code tray.plugins.dir}. Tray reads only the package's {@code helix-plugin.json}, from the zip's
 * directory, without extracting anything: its id, version and kind, which must match the file name. It doesn't check
 * signatures; every worker checks the package against its own trusted keys before it stages it.
 */
@Component
public class PluginPackages {

  /** The package format's file name: {@code <id>-<version>.hpk}. */
  static final Pattern FILE = Pattern.compile(
      "([a-z][a-z0-9-]{1,63}?)-(\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?)\\.hpk");
  static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]{1,63}");
  static final Pattern VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?");
  static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  /** The manifest is small; a bigger one isn't read. */
  static final long MAX_MANIFEST = 64 * 1024;
  /** A package with more entries than this is refused before any is read. */
  static final int MAX_ENTRIES = 10_000;
  static final String MANIFEST = "helix-plugin.json";

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  /** One uploaded package. */
  public record Package(String sha256, String id, String version, String kind, String fileName, long size,
      Instant uploadedAt, String uploadedBy) {}

  private final JdbcClient jdbc;
  private final PluginSyncProperties props;
  private final JsonMapper json;
  private final Clock clock;

  PluginPackages(JdbcClient jdbc, PluginSyncProperties props, JsonMapper json, Clock clock) {
    this.jdbc = jdbc;
    this.props = props;
    this.json = json;
    this.clock = clock;
  }

  Path dir() throws IOException {
    Path d = Path.of(props.dir()).toAbsolutePath().normalize();
    Files.createDirectories(d);
    return d;
  }

  /** Where the package with this SHA-256 is kept; empty when there is none. */
  public Optional<Path> file(String sha256) throws IOException {
    if (sha256 == null || !SHA256.matcher(sha256).matches() || find(sha256).isEmpty()) {
      return Optional.empty();
    }
    Path f = dir().resolve(sha256 + ".hpk");
    return Files.isRegularFile(f) ? Optional.of(f) : Optional.empty();
  }

  /**
   * Stores an uploaded package. The body goes to a temporary file first, with its size limit and SHA-256; then the
   * manifest is read and checked. The same file again is answered as it is; another file for an id and version Tray
   * already has is refused (409): upload a new version instead.
   */
  public Package upload(InputStream body, String fileName, String actor) throws IOException {
    var m = fileName == null ? null : FILE.matcher(fileName);
    if (m == null || !m.matches()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "bad_package_name",
          "A plugin package is named <id>-<version>.hpk, as the package format has it: " + fileName);
    }
    Path dir = dir();
    Path tmp = Files.createTempFile(dir, "upload-", ".part");
    try {
      String sha = copy(body, tmp, props.maxPackageBytes());
      long size = Files.size(tmp);
      JsonNode manifest = manifest(tmp);
      String id = text(manifest, "id");
      String version = text(manifest, "version");
      String kind = text(manifest, "kind");
      if (!m.group(1).equals(id) || !m.group(2).equals(version)) {
        throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "bad_package",
            fileName + " holds " + id + " " + version + ", not what its name says");
      }
      if (!"pdi".equals(kind) && !"both".equals(kind)) {
        throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "bad_package",
            id + " " + version + " is of kind " + kind + ": Tray workers take only pdi and both packages");
      }
      Optional<Package> same = find(sha);
      if (same.isPresent()) {
        return same.get();
      }
      Optional<Package> other = findVersion(id, version);
      if (other.isPresent()) {
        throw new ApiException(HttpStatus.CONFLICT, "package_exists", "Tray already has " + id + " " + version
            + " with another SHA-256 (" + other.get().sha256() + "); upload a new version instead");
      }
      Files.move(tmp, dir.resolve(sha + ".hpk"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      Instant now = clock.instant();
      jdbc.sql("""
              INSERT INTO tray_plugin_package (sha256, plugin_id, version, kind, file_name, size_bytes, uploaded_at,
                uploaded_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
          .params(sha, id, version, kind, fileName, size, Timestamp.from(now), clean(actor)).update();
      audit.info("plugin package uploaded: {} {} sha256={} size={} by {}", id, version, sha, size, clean(actor));
      return new Package(sha, id, version, kind, fileName, size, now, clean(actor));
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  /** Copies at most {@code max} bytes and answers their SHA-256; a bigger body is refused (413). */
  private static String copy(InputStream in, Path to, long max) throws IOException {
    MessageDigest d;
    try {
      d = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    try (in; OutputStream out = Files.newOutputStream(to)) {
      byte[] buf = new byte[65536];
      long total = 0;
      for (int n; (n = in.read(buf)) > 0; ) {
        total += n;
        if (total > max) {
          throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "package_too_large",
              "A plugin package may be at most " + max / (1024 * 1024) + " MB (tray.plugins.max-package-mb)");
        }
        d.update(buf, 0, n);
        out.write(buf, 0, n);
      }
      if (total == 0) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "bad_package", "The upload is empty");
      }
    }
    return HexFormat.of().formatHex(d.digest());
  }

  /** The package's helix-plugin.json, read from the zip's directory with nothing extracted. */
  JsonNode manifest(Path file) throws IOException {
    try (ZipFile zip = new ZipFile(file.toFile())) {
      if (zip.size() > MAX_ENTRIES) {
        throw bad("it has " + zip.size() + " entries, more than " + MAX_ENTRIES);
      }
      ZipEntry e = zip.getEntry(MANIFEST);
      if (e == null || e.isDirectory()) {
        throw bad("it has no " + MANIFEST);
      }
      if (e.getSize() > MAX_MANIFEST) {
        throw bad("its " + MANIFEST + " is larger than " + MAX_MANIFEST / 1024 + " KB");
      }
      byte[] bytes;
      try (InputStream in = zip.getInputStream(e)) {
        bytes = in.readNBytes((int) MAX_MANIFEST + 1);
      }
      if (bytes.length > MAX_MANIFEST) {
        throw bad("its " + MANIFEST + " is larger than " + MAX_MANIFEST / 1024 + " KB");
      }
      JsonNode n;
      try {
        n = json.readTree(bytes);
      } catch (RuntimeException notJson) {
        throw bad("its " + MANIFEST + " isn't JSON");
      }
      if (n == null || !n.isObject() || !ID.matcher(text(n, "id")).matches()
          || !VERSION.matcher(text(n, "version")).matches()) {
        throw bad("its " + MANIFEST + " has no plugin id and version");
      }
      return n;
    } catch (ZipException e) {
      throw bad("it isn't a readable zip (" + e.getMessage() + ")");
    }
  }

  private static ApiException bad(String why) {
    return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "bad_package", "Not a plugin package: " + why);
  }

  private static String text(JsonNode n, String key) {
    JsonNode v = n.get(key);
    return v == null || !v.isString() ? "" : v.asString();
  }

  public List<Package> list() {
    return jdbc.sql(SELECT + " ORDER BY plugin_id, uploaded_at").query(this::row).list();
  }

  public Optional<Package> find(String sha256) {
    return jdbc.sql(SELECT + " WHERE sha256 = ?").param(sha256).query(this::row).optional();
  }

  public Optional<Package> findVersion(String id, String version) {
    return jdbc.sql(SELECT + " WHERE plugin_id = ? AND version = ?").params(id, version).query(this::row).optional();
  }

  /** Deletes a package no wanted set uses (409 otherwise). */
  public void delete(String sha256, String actor) throws IOException {
    Package p = find(sha256).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "unknown_package",
        "Tray has no plugin package with SHA-256 " + sha256));
    long used = jdbc.sql("SELECT COUNT(*) FROM tray_wanted_plugin WHERE plugin_id = ? AND version = ?")
        .params(p.id(), p.version()).query(Long.class).single();
    if (used > 0) {
      throw new ApiException(HttpStatus.CONFLICT, "package_in_use",
          p.id() + " " + p.version() + " is in a wanted set; change the wanted set first");
    }
    jdbc.sql("DELETE FROM tray_plugin_package WHERE sha256 = ?").param(sha256).update();
    Files.deleteIfExists(dir().resolve(sha256 + ".hpk"));
    audit.info("plugin package deleted: {} {} sha256={} by {}", p.id(), p.version(), sha256, clean(actor));
  }

  private static final String SELECT =
      "SELECT sha256, plugin_id, version, kind, file_name, size_bytes, uploaded_at, uploaded_by FROM tray_plugin_package";

  private Package row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
    OffsetDateTime at = rs.getObject(7, OffsetDateTime.class);
    return new Package(rs.getString(1).trim(), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
        rs.getLong(6), at == null ? null : at.toInstant(), rs.getString(8));
  }

  static String clean(String actor) {
    String a = actor == null ? "unknown" : actor.replaceAll("[\\r\\n\\t]", " ").strip();
    return a.length() > 200 ? a.substring(0, 200) : a;
  }
}
