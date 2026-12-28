package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.registry.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpStatus;

/**
 * Allowed folders (CWDI-371): which files and repository folders each caller may run, for jobs and for rows alike
 * ({@link SubmissionRules}). With no {@code tray.sources.allowed.*} setting, the built-in default applies: every caller
 * may run repository objects ({@code repository:/}) and no local files ({@link #BUILT_IN}). Runs of the Pentaho Server
 * (source type {@code server}) are never limited here. To allow files, or everything as before, set the rules, e.g.
 * {@code tray.sources.allowed.default=any} or {@code tray.sources.allowed.admin=file:/etl}.
 *
 * <p>Once any is set, the built-in default is gone and every caller is limited by the settings alone. {@code tray.sources.allowed.<caller>} lists what one caller may run;
 * the caller is {@code admin} (the admin token, which the Pentaho Server holds), {@code submitter} (the default submit
 * token) or the name of a named submit token. {@code tray.sources.allowed.default} is for callers without their own
 * entry; a caller with neither may run nothing. Each entry is one of:
 * <ul>
 *   <li>{@code file:/etl/finance} — files in that folder and the folders below it;</li>
 *   <li>{@code repository:/public/finance} — that repository folder and below, in any repository;</li>
 *   <li>{@code repository:prod:/public/finance} — the same, only in the repository named {@code prod};</li>
 *   <li>{@code any} — everything, for a caller that should stay unlimited.</li>
 * </ul>
 *
 * <p>While the rules are on, a file must be an absolute local path, and no path may hold a {@code ..} segment: Tray
 * can't tell where a URL, a VFS path or a relative path leads on the worker. Tray compares the path as written; it
 * can't see links on the worker's disk, so an allowed folder should hold no links to places outside it. Letter case
 * counts, also for Windows paths.
 *
 * @param allowed caller name -> allowed entries
 */
@ConfigurationProperties("tray.sources")
public record SourceRules(@DefaultValue Map<String, List<String>> allowed) {

  /** The key for callers without an entry of their own. */
  public static final String DEFAULT = "default";

  /** What applies when no {@code tray.sources.allowed.*} is set: repository objects only, no local files. */
  public static final Map<String, List<String>> BUILT_IN = Map.of(DEFAULT, List.of("repository:/"));

  /** One allowed folder: a file folder, or a repository folder in one repository or in any (null). */
  record Folder(boolean file, String repository, String path) {}

  public SourceRules {
    Map<String, List<String>> a = new TreeMap<>();
    if (allowed == null || allowed.isEmpty()) {
      allowed = BUILT_IN;
    }
    allowed.forEach((caller, entries) -> {
      List<String> clean = new ArrayList<>();
      for (String e : entries == null ? List.<String>of() : entries) {
        if (e != null && !e.isBlank()) {
          parse(caller, e.trim()); // fails start-up on a bad entry
          clean.add(e.trim());
        }
      }
      a.put(caller, List.copyOf(clean));
    });
    allowed = java.util.Collections.unmodifiableMap(a);
  }

  /** No limits: every caller may run any source (the same as {@code tray.sources.allowed.default=any}). */
  public static SourceRules off() {
    return new SourceRules(Map.of(DEFAULT, List.of("any")));
  }

  /** The rules in force when nothing is set: {@link #BUILT_IN}. */
  public static SourceRules builtIn() {
    return new SourceRules(Map.of());
  }

  /** Whether allowed folders limit anyone: false only when every caller may run anything. */
  public boolean on() {
    List<String> fallback = allowed.get(DEFAULT);
    return fallback == null || !fallback.contains("any")
        || !allowed.values().stream().allMatch(e -> e.contains("any"));
  }

  /** @throws ApiException 403 {@code source_not_allowed} when this caller may not run this source */
  public void check(JobSource source, String caller) {
    if (!on()) {
      return;
    }
    List<String> entries = allowed.containsKey(caller) ? allowed.get(caller) : allowed.get(DEFAULT);
    String setting = "tray.sources.allowed." + (allowed.containsKey(caller) ? caller : DEFAULT);
    if (entries == null || entries.isEmpty()) {
      throw refused(caller + " may run no sources: allowed folders are on (tray.sources.allowed.*) and neither "
          + "tray.sources.allowed." + caller + " nor tray.sources.allowed.default lists any");
    }
    if (entries.contains("any")) {
      return;
    }
    boolean file = "file".equals(source.type());
    String path = file ? source.path().replace('\\', '/') : source.path();
    String why = unsafe(path, file);
    if (why != null) {
      throw refused("with allowed folders on, " + why);
    }
    for (String e : entries) {
      Folder f = parse(caller, e);
      if (f.file() == file && within(path, f.path())
          && (file || f.repository() == null || f.repository().equals(source.repository()))) {
        return;
      }
    }
    if (file && allowed.equals(BUILT_IN)) {
      throw refused("Tray runs no local files unless allowed: set tray.sources.allowed.* (for example "
          + "tray.sources.allowed." + caller + "=file:/etl) to allow a folder");
    }
    throw refused("this " + (file ? "file" : "repository object") + " isn't in a folder " + caller
        + " may run (" + setting + ")");
  }

  /** Why Tray can't check where this path leads, or null. */
  private static String unsafe(String path, boolean file) {
    if (file && (path.contains("://") || path.toLowerCase(Locale.ROOT).startsWith("zip:"))) {
      return "a file must be a local path, not a URL or VFS path";
    }
    boolean absolute = path.startsWith("/") || (file && path.matches("^[A-Za-z]:/.*"));
    if (!absolute) {
      return "the path must be absolute";
    }
    for (String segment : path.split("/")) {
      if (segment.equals("..") || segment.equals(".")) {
        return "the path may not hold . or .. segments";
      }
    }
    return null;
  }

  private static boolean within(String path, String folder) {
    return folder.equals("/") || path.equals(folder) || path.startsWith(folder + "/");
  }

  static Folder parse(String caller, String entry) {
    String where = "tray.sources.allowed." + caller + " entry '" + entry + "'";
    if (entry.equals("any")) {
      return null;
    }
    boolean file = entry.startsWith("file:");
    if (!file && !entry.startsWith("repository:")) {
      throw new IllegalArgumentException(where + " must start with file: or repository:, or be any");
    }
    String rest = entry.substring(file ? 5 : 11);
    String repository = null;
    if (!file && !rest.startsWith("/")) {
      int colon = rest.indexOf(':');
      if (colon <= 0) {
        throw new IllegalArgumentException(where + ": write repository:/folder or repository:<name>:/folder");
      }
      repository = rest.substring(0, colon);
      rest = rest.substring(colon + 1);
    }
    String path = file ? rest.replace('\\', '/') : rest;
    while (path.length() > 1 && path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    String why = unsafe(path, file);
    if (why != null) {
      throw new IllegalArgumentException(where + ": " + why);
    }
    return new Folder(file, repository, path);
  }

  private static ApiException refused(String message) {
    return new ApiException(HttpStatus.FORBIDDEN, "source_not_allowed", "Not allowed: " + message + ".");
  }
}
