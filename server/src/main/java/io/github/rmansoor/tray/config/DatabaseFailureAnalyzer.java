package io.github.rmansoor.tray.config;

import java.util.Locale;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.diagnostics.FailureAnalyzer;

/**
 * CWDI-463: says plainly what is wrong when Tray can't use its database at start, instead of a chain of bean errors.
 * Uses only the database's own message, which names the user or database but never the password or the URL.
 */
public class DatabaseFailureAnalyzer implements FailureAnalyzer {

  @Override
  public FailureAnalysis analyze(Throwable failure) {
    // Innermost first: Spring's outer errors repeat their causes' messages, and only the database's own is worth quoting.
    java.util.List<Throwable> chain = new java.util.ArrayList<>();
    for (Throwable t = failure; t != null && !chain.contains(t); t = t.getCause()) {
      chain.add(0, t);
    }
    for (Throwable t : chain) {
      String m = t.getMessage() == null ? "" : t.getMessage();
      String lower = m.toLowerCase(Locale.ROOT);
      if (lower.contains("non-empty schema") && lower.contains("no schema history table")) {
        return new FailureAnalysis(
            "Tray's database already holds tables that aren't Tray's, so Tray won't create its own there.",
            "Give Tray an empty database of its own, e.g. as the PostgreSQL superuser:\n"
                + "  CREATE ROLE tray LOGIN PASSWORD '...';\n"
                + "  CREATE DATABASE tray OWNER tray;\n"
                + "then point SPRING_DATASOURCE_URL at it. Tray creates and upgrades its tables itself.", failure);
      }
      if (lower.contains("permission denied for schema")) {
        return new FailureAnalysis("Tray's database user may not create tables: " + firstLine(m) + ".",
            "Make Tray's user the owner of its database (CREATE DATABASE tray OWNER tray), or, as the owner:\n"
                + "  GRANT CREATE ON SCHEMA public TO tray;\n"
                + "Since PostgreSQL 15 the public schema no longer lets every user create tables.", failure);
      }
      if (t instanceof java.sql.SQLException && (lower.contains("does not exist")
          || lower.contains("authentication failed") || lower.contains("connection to")
          || lower.contains("connection refused"))) {
        return new FailureAnalysis("Tray can't reach its database: " + firstLine(m) + ".",
            "Check SPRING_DATASOURCE_URL (jdbc:postgresql://host:5432/tray), SPRING_DATASOURCE_USERNAME and "
                + "SPRING_DATASOURCE_PASSWORD, and that the database exists and accepts connections from this "
                + "machine. See \"Database\" in the admin guide.", failure);
      }
    }
    return null;
  }

  private static String firstLine(String m) {
    String s = m.strip();
    int nl = s.indexOf('\n');
    s = nl < 0 ? s : s.substring(0, nl);
    return s.replaceFirst("^(FATAL|ERROR):\\s*", "").replaceAll("\\.$", "");
  }
}
