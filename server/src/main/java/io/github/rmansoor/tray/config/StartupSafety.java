package io.github.rmansoor.tray.config;

import io.github.rmansoor.tray.config.TrayProperties.Mode;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * CWDI-462: Tray's start-up check of its mode. Runs while the beans are made, so before Tray answers on its port.
 *
 * <p>Production mode (the default) refuses to start, with every problem in one message, when:
 * <ul>
 *   <li>a token is weak: under 32 characters, under 10 different characters, or a placeholder;</li>
 *   <li>https is off and Tray answers on more than loopback, unless {@code tray.http.allowed=true} (then a WARN at
 *       every start);</li>
 *   <li>{@code tray.dev-mode} is on (it lets workers register loopback addresses);</li>
 *   <li>the database isn't PostgreSQL (CWDI-463): H2 is for evaluation only.</li>
 * </ul>
 * Turning approval off on purpose is allowed, with a WARN.
 *
 * <p>Evaluation mode refuses to start unless Tray answers on loopback only. In either mode, a database other than H2 or
 * PostgreSQL is refused: Tray has migrations for those two only. Token values and database URLs never appear in a
 * message.
 */
@Component
public class StartupSafety {

  private static final Logger log = LoggerFactory.getLogger(StartupSafety.class);

  static final int MIN_LENGTH = 32;
  static final int MIN_DIFFERENT = 10;
  /** Parts of the values people type in place of a real token. Compared ignoring case. */
  static final List<String> PLACEHOLDERS = List.of("changeme", "change-me", "change_me", "example", "password",
      "secret", "default", "dev-", "test-", "xxxxxxxx", "12345678");

  /** What the check found: the line saying the mode, warnings to log, and problems that stop Tray. */
  record Result(String modeLine, List<String> warnings, List<String> problems) {}

  public StartupSafety(TrayProperties props, Environment env) {
    Result r = check(props, env::getProperty);
    log.info(r.modeLine());
    r.warnings().forEach(log::warn);
    if (!r.problems().isEmpty()) {
      throw new UnsafeSettingsException(r);
    }
  }

  /** @param setting a setting by its property name, null when not set */
  static Result check(TrayProperties p, Function<String, String> setting) {
    List<String> warnings = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    boolean evaluation = p.mode() == Mode.EVALUATION;
    String address = blankToNull(setting.apply("server.address"));
    boolean loopback = address != null && isLoopback(address);
    String where = address == null ? "every address (server.address isn't set)" : address;

    String modeLine;
    if (setting.apply("tray.mode") == null) {
      modeLine = "Tray runs in production mode, the default because tray.mode (TRAY_MODE) isn't set: it needs https, "
          + "strong tokens, and approval of new workers. For a try-out on this machine only, set TRAY_MODE=evaluation "
          + "and server.address=127.0.0.1.";
    } else if (evaluation) {
      modeLine = "Tray runs in evaluation mode (tray.mode=evaluation): on this machine only, for a try-out or the "
          + "Tray bundled with a Helix server. Use production mode for workers on other machines.";
    } else {
      modeLine = "Tray runs in production mode (tray.mode=production): it needs https, strong tokens, and approval "
          + "of new workers.";
    }

    String database = database(setting.apply("spring.datasource.url"));
    if (database.equals("other")) {
      problems.add("spring.datasource.url (SPRING_DATASOURCE_URL) names a database Tray can't use. Tray runs on "
          + "PostgreSQL (jdbc:postgresql://host:5432/tray), or on H2 in evaluation mode.");
    }

    if (evaluation) {
      if (!loopback) {
        problems.add("evaluation mode answers on this machine only, but Tray would answer on " + where
            + ". Set server.address=127.0.0.1, or use production mode (TRAY_MODE=production).");
      }
      return new Result(modeLine, warnings, problems);
    }

    token(problems, p.registrationToken(), "TRAY_REGISTRATION_TOKEN", "tray.registration-token");
    token(problems, p.adminToken(), "TRAY_ADMIN_TOKEN", "tray.admin-token");
    if (!p.submitToken().isEmpty()) {
      token(problems, p.submitToken(), "TRAY_SUBMIT_TOKEN", "tray.submit-token");
    }
    for (Map.Entry<String, String> e : p.submitters().entrySet()) {
      token(problems, e.getValue(), "TRAY_SUBMITTERS_" + e.getKey().toUpperCase(Locale.ROOT).replace('-', '_'),
          "tray.submitters." + e.getKey());
    }

    if (database.equals("h2")) {
      problems.add("the database is H2, which is for evaluation only. Production needs PostgreSQL: set "
          + "SPRING_DATASOURCE_URL=jdbc:postgresql://host:5432/tray, SPRING_DATASOURCE_USERNAME and "
          + "SPRING_DATASOURCE_PASSWORD (see \"Database\" in the admin guide).");
    }

    if (p.devMode()) {
      problems.add("tray.dev-mode (TRAY_DEV_MODE) is on. It lets workers register loopback addresses and is for "
          + "local testing only: turn it off, or use evaluation mode (TRAY_MODE=evaluation, server.address=127.0.0.1).");
    }

    if (!https(setting)) {
      if (Boolean.parseBoolean(setting.apply("tray.http.allowed"))) {
        warnings.add("Tray serves plain http on " + where + " because tray.http.allowed (TRAY_HTTP_ALLOWED) is true. "
            + "Tokens, job parameters and anything else Tray sends or receives travel unencrypted unless a TLS proxy "
            + "is the only way to reach Tray. Make sure it is, or give Tray a certificate (server.ssl.*).");
      } else if (!loopback) {
        problems.add("https is off and Tray would answer on " + where + ". Give Tray a certificate (server.ssl.*), "
            + "or put a TLS proxy on this machine in front of it and set server.address=127.0.0.1, or, behind a TLS "
            + "proxy on another machine, set tray.http.allowed=true (TRAY_HTTP_ALLOWED).");
      }
    }

    if (!p.approvalRequired()) {
      warnings.add("tray.approval-required (TRAY_APPROVAL_REQUIRED) is false: any worker that knows the registration "
          + "token is used without an administrator's approval.");
    }
    return new Result(modeLine, warnings, problems);
  }

  /** h2, postgresql or other, from the JDBC URL; never returns any part of the URL itself. */
  static String database(String url) {
    String u = url == null ? "" : url.trim().toLowerCase(Locale.ROOT);
    if (u.isEmpty() || u.startsWith("jdbc:h2:")) {
      return "h2";
    }
    return u.startsWith("jdbc:postgresql:") ? "postgresql" : "other";
  }

  /** Adds what is wrong with one token, naming it but never showing its value. */
  private static void token(List<String> problems, String value, String env, String property) {
    String why = weakness(value);
    if (why != null) {
      problems.add(env + " (" + property + ") " + why + ". Make a new one with: openssl rand -base64 32");
    }
  }

  /** Why a token is too weak for production, or null. Never quotes the token. */
  static String weakness(String token) {
    String t = token == null ? "" : token;
    if (t.length() < MIN_LENGTH) {
      return "is too short: " + t.length() + " characters, at least " + MIN_LENGTH + " needed";
    }
    long different = t.chars().distinct().count();
    if (different < MIN_DIFFERENT) {
      return "has only " + different + " different characters, at least " + MIN_DIFFERENT + " needed";
    }
    String lower = t.toLowerCase(Locale.ROOT);
    for (String ph : PLACEHOLDERS) {
      if (lower.contains(ph)) {
        return "looks like a placeholder (it contains \"" + ph + "\")";
      }
    }
    return null;
  }

  /** Whether Spring Boot serves https: a certificate, key store or SSL bundle is set, and SSL isn't turned off. */
  static boolean https(Function<String, String> setting) {
    if ("false".equalsIgnoreCase(blankToNull(setting.apply("server.ssl.enabled")))) {
      return false;
    }
    return blankToNull(setting.apply("server.ssl.bundle")) != null
        || blankToNull(setting.apply("server.ssl.key-store")) != null
        || blankToNull(setting.apply("server.ssl.certificate")) != null;
  }

  static boolean isLoopback(String address) {
    try {
      return InetAddress.getByName(address).isLoopbackAddress();
    } catch (Exception e) {
      return false;
    }
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  /** Thrown when the settings aren't safe for the mode; {@link UnsafeSettingsFailureAnalyzer} prints it. */
  public static final class UnsafeSettingsException extends IllegalStateException {
    private final transient Result result;

    UnsafeSettingsException(Result result) {
      super("Tray won't start: " + String.join(" ", result.problems()));
      this.result = result;
    }

    Result result() {
      return result;
    }
  }
}
