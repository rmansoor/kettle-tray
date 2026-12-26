package io.github.rmansoor.tray.plugins;

import io.github.rmansoor.tray.registry.ApiException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The plugins each worker label must have (CWDI-366): a wanted set per selector, {@code *} for every worker or
 * {@code key=value} for the workers with that label. Exact versions only, each one a package uploaded to Tray, so a
 * fleet runs exactly what the admin chose. A worker's wanted plugins are the union of the sets its labels select.
 */
@Component
public class WantedPlugins {

  public static final String ALL = "*";
  /** A label as workers report it (key and value as in placement). */
  static final Pattern SELECTOR = Pattern.compile("[A-Za-z0-9_.-]{1,64}=[A-Za-z0-9_.:/-]{1,128}");
  static final int MAX_PLUGINS = 64;

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  /** One wanted set. */
  public record WantedSet(String selector, Map<String, String> plugins, boolean removeOthers, Instant updatedAt,
      String updatedBy) {}

  private final JdbcClient jdbc;
  private final PluginPackages packages;
  private final Clock clock;

  WantedPlugins(JdbcClient jdbc, PluginPackages packages, Clock clock) {
    this.jdbc = jdbc;
    this.packages = packages;
    this.clock = clock;
  }

  static void checkSelector(String selector) {
    if (!ALL.equals(selector) && (selector == null || !SELECTOR.matcher(selector).matches())) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "bad_selector",
          "A wanted set is for * (every worker) or for a label written key=value: " + selector);
    }
  }

  /** Sets the wanted plugins of a selector. Every version must be a package uploaded to Tray (422 otherwise). */
  @Transactional
  public WantedSet put(String selector, Map<String, String> plugins, boolean removeOthers, String actor) {
    checkSelector(selector);
    Map<String, String> wanted = new TreeMap<>(plugins == null ? Map.of() : plugins);
    if (wanted.size() > MAX_PLUGINS) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "bad_wanted_set", "At most " + MAX_PLUGINS + " plugins per set");
    }
    List<String> missing = new ArrayList<>();
    for (Map.Entry<String, String> e : wanted.entrySet()) {
      if (!PluginPackages.ID.matcher(e.getKey()).matches() || e.getValue() == null
          || !PluginPackages.VERSION.matcher(e.getValue()).matches()) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "bad_wanted_set",
            "Write each plugin as id: exact version, such as cdc-plugin: 1.3.0 (" + e.getKey() + ": " + e.getValue()
                + ")");
      }
      if (packages.findVersion(e.getKey(), e.getValue()).isEmpty()) {
        missing.add(e.getKey() + " " + e.getValue());
      }
    }
    if (!missing.isEmpty()) {
      throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "package_missing",
          "Upload these packages to Tray first: " + String.join(", ", missing));
    }
    Instant now = clock.instant();
    String who = PluginPackages.clean(actor);
    int updated = jdbc.sql("UPDATE tray_wanted_set SET remove_others = ?, updated_at = ?, updated_by = ? WHERE selector = ?")
        .params(removeOthers, Timestamp.from(now), who, selector).update();
    if (updated == 0) {
      jdbc.sql("INSERT INTO tray_wanted_set (selector, remove_others, updated_at, updated_by) VALUES (?, ?, ?, ?)")
          .params(selector, removeOthers, Timestamp.from(now), who).update();
    }
    jdbc.sql("DELETE FROM tray_wanted_plugin WHERE selector = ?").param(selector).update();
    for (Map.Entry<String, String> e : wanted.entrySet()) {
      jdbc.sql("INSERT INTO tray_wanted_plugin (selector, plugin_id, version) VALUES (?, ?, ?)")
          .params(selector, e.getKey(), e.getValue()).update();
    }
    audit.info("wanted plugins for {} set by {}: {}{}", selector, who, wanted, removeOthers ? " (remove others)" : "");
    return new WantedSet(selector, wanted, removeOthers, now, who);
  }

  /** Every wanted set, by selector. */
  public List<WantedSet> list() {
    Map<String, Map<String, String>> plugins = new LinkedHashMap<>();
    jdbc.sql("SELECT selector, plugin_id, version FROM tray_wanted_plugin ORDER BY selector, plugin_id")
        .query(rs -> {
          plugins.computeIfAbsent(rs.getString(1), k -> new TreeMap<>()).put(rs.getString(2), rs.getString(3));
        });
    return jdbc.sql("SELECT selector, remove_others, updated_at, updated_by FROM tray_wanted_set ORDER BY selector")
        .query((rs, i) -> {
          OffsetDateTime at = rs.getObject(3, OffsetDateTime.class);
          return new WantedSet(rs.getString(1), Map.copyOf(plugins.getOrDefault(rs.getString(1), Map.of())),
              rs.getBoolean(2), at == null ? null : at.toInstant(), rs.getString(4));
        }).list();
  }

  @Transactional
  public void delete(String selector, String actor) {
    checkSelector(selector);
    int n = jdbc.sql("DELETE FROM tray_wanted_set WHERE selector = ?").param(selector).update();
    if (n == 0) {
      throw new ApiException(HttpStatus.NOT_FOUND, "unknown_wanted_set", "No wanted set for " + selector);
    }
    audit.info("wanted plugins for {} deleted by {}", selector, PluginPackages.clean(actor));
  }
}
