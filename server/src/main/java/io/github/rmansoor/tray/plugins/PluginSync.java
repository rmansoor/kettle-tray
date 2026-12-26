package io.github.rmansoor.tray.plugins;

import io.github.rmansoor.tray.config.PluginSyncProperties;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps worker plugins in step with the wanted sets (CWDI-366). For each worker: the union of the sets its labels
 * select, the changes from the plugins it reported at registration (CWDI-364), and how its update goes.
 *
 * <p>A worker that differs is told in its heartbeat ack ({@link Directive}). It downloads the packages from Tray,
 * checks and stages them, drains itself, waits until its runs end (no run is cut off, and there is no time limit),
 * and then exits; its launcher or service manager starts it again, and Kettle applies the staged changes before it
 * loads its plugins (CWDI-361). It reports each step in its heartbeats. When it registers again with the wanted
 * plugins it is in step.
 *
 * <p>At most {@code tray.plugins.max-updating-per-label} workers sharing a wanted set update at once; the others are
 * queued, the lowest worker id first. A worker that is updating gets no new jobs ({@link #updating()}). A failed update
 * isn't tried again until the wanted set changes. Two sets that want different versions of one plugin are a conflict:
 * shown, and nothing changes on that worker.
 */
@Component
public class PluginSync {

  /** The capability a worker's Tray plugin advertises when it can update its plugins. */
  public static final String CAPABILITY = "plugin-sync";
  /** Why dispatch leaves an updating worker out; {@code Dispatcher.why} reads it as busy. */
  public static final String UPDATING = "updating its plugins";

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  public enum State {
    IN_STEP, DIFFERS, QUEUED, STAGING, WAITING_FOR_RUNS, RESTARTING, FAILED, CONFLICT, NOT_SUPPORTED;

    /** Past "differs": the worker works on the update. */
    public boolean updating() {
      return this == STAGING || this == WAITING_FOR_RUNS || this == RESTARTING;
    }

    @com.fasterxml.jackson.annotation.JsonValue
    public String json() {
      return name().toLowerCase();
    }

    static State of(String s) {
      if (s == null) {
        return null;
      }
      try {
        return valueOf(s.toUpperCase());
      } catch (IllegalArgumentException e) {
        return null;
      }
    }
  }

  /** One change a worker needs: {@code install}, {@code change} (to another version) or {@code remove}. */
  public record Change(String kind, String id, String from, String to) {}

  /**
   * A worker's plugins against its wanted sets.
   *
   * @param wantedId a fingerprint of the wanted plugins, the id the worker's reports refer to
   */
  public record Status(String workerId, String name, Map<String, String> labels, List<String> selectors,
      Map<String, String> wanted, boolean removeOthers, Map<String, String> reported, List<Change> changes,
      State state, String message, Integer waitingRuns, Instant since, String wantedId) {}

  /** One package a worker is to have, and where it downloads it. */
  public record WantedPackage(String id, String version, String sha256, long size, String download) {}

  /** What a heartbeat ack tells a worker that differs. */
  public record Directive(String wantedId, List<WantedPackage> wanted, boolean removeOthers) {}

  /** What a worker says about its update in a heartbeat. */
  public record Report(String wantedId, String state, String message, Integer waitingRuns) {}

  private record Stored(String wantedId, State state, String message, Integer waitingRuns, Instant at) {}

  private final WorkerRepository workers;
  private final WantedPlugins wantedSets;
  private final PluginPackages packages;
  private final JdbcClient jdbc;
  private final JsonMapper json;
  private final PluginSyncProperties props;
  private final Clock clock;

  PluginSync(WorkerRepository workers, WantedPlugins wantedSets, PluginPackages packages, JdbcClient jdbc,
      JsonMapper json, PluginSyncProperties props, Clock clock) {
    this.workers = workers;
    this.wantedSets = wantedSets;
    this.packages = packages;
    this.jdbc = jdbc;
    this.json = json;
    this.props = props;
    this.clock = clock;
  }

  /** Every worker a wanted set applies to, with its state; rolling decides who is queued. */
  public List<Status> statuses() {
    List<WantedPlugins.WantedSet> sets = wantedSets.list();
    if (sets.isEmpty()) {
      return List.of();
    }
    Map<String, Stored> stored = stored();
    List<Status> first = new ArrayList<>();
    for (WorkerRow w : workers.findAll()) {
      if (w.legacy() || w.state() == WorkerState.DEREGISTERED) {
        continue;
      }
      Status s = statusBeforeRolling(w, sets, stored.get(w.workerId()));
      if (s != null) {
        first.add(s);
      }
    }
    // rolling: a selector's updating workers take its slots; then waiting ones in id order, while every selector of
    // theirs has a slot free
    Map<String, Integer> busy = new HashMap<>();
    first.stream().filter(s -> s.state().updating()).forEach(s -> s.selectors().forEach(sel -> busy.merge(sel, 1, Integer::sum)));
    List<Status> out = new ArrayList<>();
    for (Status s : first.stream().sorted(Comparator.comparing(Status::workerId)).toList()) {
      if (s.state() != State.DIFFERS) {
        out.add(s);
        continue;
      }
      boolean free = s.selectors().stream().allMatch(sel -> busy.getOrDefault(sel, 0) < props.maxUpdatingPerLabel());
      if (free) {
        s.selectors().forEach(sel -> busy.merge(sel, 1, Integer::sum));
        out.add(s);
      } else {
        out.add(new Status(s.workerId(), s.name(), s.labels(), s.selectors(), s.wanted(), s.removeOthers(),
            s.reported(), s.changes(), State.QUEUED, "another worker with the same wanted plugins is updating first",
            null, s.since(), s.wantedId()));
      }
    }
    return out;
  }

  public Optional<Status> status(String workerId) {
    return statuses().stream().filter(s -> s.workerId().equals(workerId)).findFirst();
  }

  /** Workers that are updating their plugins, and so get no new jobs. */
  public Set<String> updating() {
    return statuses().stream().filter(s -> s.state().updating()).map(Status::workerId)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /** What the worker's heartbeat ack says: present while it differs and may go ahead, or is updating. */
  public Directive directive(String workerId) {
    Optional<Status> s = status(workerId);
    if (s.isEmpty() || !(s.get().state() == State.DIFFERS || s.get().state() == State.STAGING
        || s.get().state() == State.WAITING_FOR_RUNS)) {
      return null;
    }
    List<WantedPackage> wanted = new ArrayList<>();
    for (Map.Entry<String, String> e : s.get().wanted().entrySet()) {
      packages.findVersion(e.getKey(), e.getValue()).ifPresent(p -> wanted.add(new WantedPackage(p.id(),
          p.version(), p.sha256(), p.size(), "/api/v1/workers/" + workerId + "/plugin-packages/" + p.sha256())));
    }
    return new Directive(s.get().wantedId(), wanted, s.get().removeOthers());
  }

  /** Whether this worker may download this package now: it is in its wanted set, and the worker needs it. */
  public boolean mayDownload(String workerId, String sha256) {
    Directive d = directive(workerId);
    return d != null && d.wanted().stream().anyMatch(p -> p.sha256().equals(sha256));
  }

  /**
   * Records what a worker says in a heartbeat. A report about another wanted set than the current one is old news and
   * dropped. When the worker is in step, what was stored is cleared.
   */
  public void afterHeartbeat(String workerId, Report r) {
    Optional<Status> s = status(workerId);
    if (s.isEmpty() || s.get().state() == State.IN_STEP) {
      clear(workerId);
      return;
    }
    if (r == null || r.wantedId() == null || !r.wantedId().equals(s.get().wantedId())) {
      return;
    }
    State state = State.of(r.state());
    if (state == null || !(state.updating() || state == State.FAILED)) {
      return;
    }
    Stored before = stored().get(workerId);
    String message = r.message() == null ? null : trim(r.message(), 500);
    jdbc.sql("""
            UPDATE tray_worker SET plugin_sync_wanted = ?, plugin_sync_state = ?, plugin_sync_message = ?,
              plugin_sync_waiting_runs = ?, plugin_sync_at = ? WHERE worker_id = ?""")
        .params(r.wantedId(), state.json(), message, r.waitingRuns(), Timestamp.from(clock.instant()), workerId)
        .update();
    if (before == null || before.state() != state || !r.wantedId().equals(before.wantedId())) {
      audit.info("worker={} plugin update {}: {}{}", workerId, state.json(), s.get().changes(),
          message == null ? "" : " (" + message + ")");
    }
  }

  private void clear(String workerId) {
    jdbc.sql("""
            UPDATE tray_worker SET plugin_sync_wanted = NULL, plugin_sync_state = NULL, plugin_sync_message = NULL,
              plugin_sync_waiting_runs = NULL, plugin_sync_at = NULL WHERE worker_id = ? AND plugin_sync_state IS NOT NULL""")
        .param(workerId).update();
  }

  private Map<String, Stored> stored() {
    Map<String, Stored> out = new HashMap<>();
    jdbc.sql("""
            SELECT worker_id, plugin_sync_wanted, plugin_sync_state, plugin_sync_message, plugin_sync_waiting_runs,
              plugin_sync_at FROM tray_worker WHERE plugin_sync_state IS NOT NULL""")
        .query(rs -> {
          OffsetDateTime at = rs.getObject(6, OffsetDateTime.class);
          Integer runs = rs.getObject(5) == null ? null : rs.getInt(5);
          out.put(rs.getString(1), new Stored(rs.getString(2), State.of(rs.getString(3)), rs.getString(4), runs,
              at == null ? null : at.toInstant()));
        });
    return out;
  }

  private Status statusBeforeRolling(WorkerRow w, List<WantedPlugins.WantedSet> sets, Stored stored) {
    Map<String, String> labels = labels(w.labelsJson());
    List<String> selectors = new ArrayList<>();
    Map<String, Map<String, String>> versions = new TreeMap<>(); // id -> version -> selector
    boolean removeOthers = false;
    for (WantedPlugins.WantedSet set : sets) {
      if (!applies(set.selector(), labels)) {
        continue;
      }
      selectors.add(set.selector());
      removeOthers |= set.removeOthers();
      set.plugins().forEach((id, v) -> versions.computeIfAbsent(id, k -> new TreeMap<>()).putIfAbsent(v, set.selector()));
    }
    if (selectors.isEmpty()) {
      return null;
    }
    Map<String, String> reported = reported(w.pluginsJson());
    Instant since = stored == null ? null : stored.at();
    List<String> conflicts = versions.entrySet().stream().filter(e -> e.getValue().size() > 1)
        .map(e -> e.getKey() + ": " + e.getValue().entrySet().stream().map(v -> v.getKey() + " (" + v.getValue() + ")")
            .collect(Collectors.joining(" or ")))
        .toList();
    if (!conflicts.isEmpty()) {
      return new Status(w.workerId(), w.name(), labels, selectors, Map.of(), removeOthers, reported, List.of(),
          State.CONFLICT, "the wanted sets of its labels disagree: " + String.join("; ", conflicts), null, since, null);
    }
    Map<String, String> wanted = new TreeMap<>();
    versions.forEach((id, v) -> wanted.put(id, v.keySet().iterator().next()));
    String wantedId = fingerprint(wanted, removeOthers);
    List<Change> changes = new ArrayList<>();
    if (reported != null) {
      wanted.forEach((id, v) -> {
        String have = reported.get(id);
        if (have == null) {
          changes.add(new Change("install", id, null, v));
        } else if (!have.equals(v)) {
          changes.add(new Change("change", id, have, v));
        }
      });
      if (removeOthers) {
        reported.forEach((id, v) -> {
          if (!wanted.containsKey(id)) {
            changes.add(new Change("remove", id, v, null));
          }
        });
      }
    }
    State state;
    String message = null;
    Integer waiting = null;
    if (reported != null && changes.isEmpty()) {
      state = State.IN_STEP;
      since = null;
    } else if (!w.can(CAPABILITY) || reported == null) {
      state = State.NOT_SUPPORTED;
      message = "the worker's Tray plugin can't update its plugins (it doesn't advertise " + CAPABILITY + ")";
    } else if (stored != null && wantedId.equals(stored.wantedId()) && stored.state() != null
        && !(restartedSince(w, stored) && (stored.state() == State.STAGING || stored.state() == State.WAITING_FOR_RUNS))) {
      // a worker that restarted for another reason while staging or waiting for its runs starts over (the case above
      // is skipped, so it differs again); one that restarted to apply them and still differs failed
      state = stored.state();
      message = stored.message();
      waiting = stored.waitingRuns();
      if (state == State.RESTARTING && restartedSince(w, stored)) {
        // it started again and still differs: the staged changes didn't bring the wanted plugins
        state = State.FAILED;
        message = "it restarted to apply the staged plugins but came back with the old ones: the staged changes were "
            + "lost or not applied; it isn't told again until the wanted set changes";
      }
    } else {
      state = State.DIFFERS;
    }
    return new Status(w.workerId(), w.name(), labels, selectors, wanted, removeOthers, reported,
        List.copyOf(changes), state, message, waiting, since, wantedId);
  }

  /** The worker's process started after its last report: it restarted since. */
  private static boolean restartedSince(WorkerRow w, Stored stored) {
    return w.startedAt() != null && stored.at() != null && w.startedAt().isAfter(stored.at());
  }

  static boolean applies(String selector, Map<String, String> labels) {
    if (WantedPlugins.ALL.equals(selector)) {
      return true;
    }
    int eq = selector.indexOf('=');
    return eq > 0 && selector.substring(eq + 1).equals(labels.get(selector.substring(0, eq)));
  }

  /** The Plugin Manager plugins the worker reported (id to version); null when it reported none. */
  private Map<String, String> reported(String pluginsJson) {
    if (pluginsJson == null || pluginsJson.isBlank()) {
      return null;
    }
    Map<String, String> out = new TreeMap<>();
    JsonNode list = json.readTree(pluginsJson);
    for (JsonNode p : list) {
      if ("plugin-manager".equals(p.path("source").asString("")) && p.hasNonNull("version")) {
        out.put(p.path("id").asString(""), p.path("version").asString(""));
      }
    }
    return out;
  }

  private Map<String, String> labels(String labelsJson) {
    if (labelsJson == null || labelsJson.isBlank()) {
      return Map.of();
    }
    Map<String, String> m = json.readValue(labelsJson, new TypeReference<LinkedHashMap<String, String>>() {});
    return m == null ? Map.of() : m;
  }

  static String fingerprint(Map<String, String> wanted, boolean removeOthers) {
    StringBuilder sb = new StringBuilder(removeOthers ? "remove-others\n" : "keep-others\n");
    new TreeMap<>(wanted).forEach((id, v) -> sb.append(id).append('=').append(v).append('\n'));
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(d).substring(0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String trim(String s, int max) {
    String t = s.replaceAll("[\\r\\n\\t]", " ").strip();
    return t.length() > max ? t.substring(0, max) : t;
  }
}
