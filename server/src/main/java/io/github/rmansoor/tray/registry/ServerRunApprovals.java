package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.api.Dtos.RunKey;
import io.github.rmansoor.tray.api.Dtos.ServerRuns;
import io.github.rmansoor.tray.config.BundledWorkerProperties;
import io.github.rmansoor.tray.registry.WorkerRepository.ServerRunsRow;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.net.InetAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Whether a worker may get runs of the Pentaho Server. That needs a separate approval by an administrator, always.
 * It belongs to the worker's keys, its address and its labels: when one of them changes, or its secret is reset, the
 * approval ends, and an administrator approves again after comparing the fingerprint with the worker's log.
 */
@Component
public class ServerRunApprovals {

  /** The worker refuses jobs from a file or its own repository: a start that didn't come through Tray isn't run. */
  public static final String SERVER_RUNS_ONLY = "server-runs-only";

  public static final String NOT_OFFERED = "not_offered";
  public static final String NOT_SECURE = "not_secure";
  public static final String NEEDS_APPROVAL = "needs_approval";
  public static final String APPROVED = "approved";
  /** Who approved, in the approval and the audit line, when Tray approved the bundled worker by itself. */
  public static final String BUNDLED_SETUP = "bundled setup";

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  private static final TypeReference<List<RunKey>> KEYS = new TypeReference<>() {};
  private static final TypeReference<Map<String, String>> LABELS = new TypeReference<>() {};

  /** What an approval was given for. */
  record Approval(String fingerprint, String advertisedUrl, Map<String, String> labels, String by, Instant at) {}

  private final WorkerRepository repo;
  private final JsonMapper json;
  private final Clock clock;
  private final BundledWorkerProperties bundled;

  public ServerRunApprovals(WorkerRepository repo, JsonMapper json, Clock clock, BundledWorkerProperties bundled) {
    this.repo = repo;
    this.json = json;
    this.clock = clock;
    this.bundled = bundled;
  }

  /** The worker's state for server runs, for the worker list and detail. */
  public ServerRuns describe(WorkerRow w) {
    return describe(w, repo.findServerRuns(w.workerId()));
  }

  /**
   * The worker's keys, if they are approved now and still the ones with this fingerprint; otherwise null. State and
   * keys come from one row, so a change in between can't mix old keys with a new approval.
   */
  public RunKeys.Pair approvedKeys(WorkerRow w, String fingerprint) {
    ServerRunsRow sr = repo.findServerRuns(w.workerId());
    if (fingerprint == null || !fingerprint.equals(sr.fingerprint()) || !APPROVED.equals(describe(w, sr).state())) {
      return null;
    }
    return RunKeys.check(json.readValue(sr.runKeysJson(), KEYS));
  }

  private ServerRuns describe(WorkerRow w, ServerRunsRow sr) {
    if (sr.fingerprint() == null) {
      return new ServerRuns(NOT_OFFERED, "The worker offers no keys for runs of the Pentaho Server, or "
          + "doesn't reach Tray over https.", null, null, null);
    }
    if (!w.can(SERVER_RUNS_ONLY)) {
      return new ServerRuns(NOT_OFFERED, "The worker isn't set to take runs of the Pentaho Server only.",
          sr.fingerprint(), null, null);
    }
    if (!secure(w.advertisedUrl())) {
      return new ServerRuns(NOT_SECURE, "The worker's address isn't https, so it gets no runs of the Pentaho Server.",
          sr.fingerprint(), null, null);
    }
    Approval a = read(sr.approvalJson());
    if (a == null) {
      return new ServerRuns(NEEDS_APPROVAL, "An administrator approves runs of the Pentaho Server on this worker after "
          + "comparing the fingerprint with the one in the worker's log.", sr.fingerprint(), null, null);
    }
    return new ServerRuns(APPROVED, null, sr.fingerprint(), a.by(), a.at());
  }

  /** True when Tray may send the worker runs of the Pentaho Server now. */
  public boolean approved(WorkerRow w) {
    return APPROVED.equals(describe(w).state());
  }

  /**
   * After a registration: stores the keys the worker offered, and ends an approval whose keys, address or labels
   * are no longer the worker's, or whose worker no longer takes server runs only.
   */
  void registered(WorkerRow w, RunKeys.Pair keys) {
    ServerRunsRow before = repo.findServerRuns(w.workerId());
    String fingerprint = keys == null ? null : keys.fingerprint();
    if (!Objects.equals(fingerprint, before.fingerprint()) || keys != null && before.runKeysJson() == null) {
      repo.setRunKeys(w.workerId(), keys == null ? null : json.writeValueAsString(keys.both()), fingerprint);
    }
    Approval a = read(before.approvalJson());
    if (a == null) {
      return;
    }
    List<String> changed = new ArrayList<>();
    if (!Objects.equals(a.fingerprint(), fingerprint)) {
      changed.add(fingerprint == null ? "it offers no keys any more" : "its keys changed");
    }
    if (!a.advertisedUrl().equals(w.advertisedUrl())) {
      changed.add("its address changed");
    }
    if (!a.labels().equals(labels(w.labelsJson()))) {
      changed.add("its labels changed");
    }
    if (!w.can(SERVER_RUNS_ONLY)) {
      changed.add("it no longer takes server runs only");
    }
    if (!changed.isEmpty()) {
      end(w, String.join(", ", changed), "worker");
    }
  }

  /**
   * After a registration: approves the worker installed with the server ({@code tray.bundled-worker.*}) by itself,
   * once for its keys, when all of this holds: it is that worker id, it needs approval (so it offers keys and takes
   * server runs only), it registered from this machine, its address is a literal loopback address, and its keys have
   * exactly the fingerprint written at the first start. Anything else leaves it to an administrator, and says why.
   */
  void approveBundled(WorkerRow w, boolean fromThisMachine) {
    if (!bundled.configured() || !bundled.workerId().equals(w.workerId())) {
      return;
    }
    ServerRunsRow sr = repo.findServerRuns(w.workerId());
    if (!NEEDS_APPROVAL.equals(describe(w, sr).state())) {
      return; // already approved, or it can't be approved at all: describe() says why
    }
    String why = null;
    if (!fromThisMachine) {
      why = "it didn't register from this machine";
    } else if (!loopbackAddress(w.advertisedUrl())) {
      why = "its address isn't a loopback address";
    } else if (!bundled.fingerprint().equals(normal(sr.fingerprint()))) {
      why = "its keys aren't the ones made when the server was installed";
    } else if (!repo.claimBundledApproval(bundled.fingerprint(), w.workerId(), clock.instant())) {
      why = "Tray approved these keys by itself once already";
    }
    if (why != null) {
      repo.insertEvent(w.workerId(), clock.instant(), w.state(), w.state(),
          "server runs not approved by Tray itself: " + why + "; an administrator approves it", "tray");
      audit.warn("bundled worker={} not approved automatically: {}", w.workerId(), why);
      return;
    }
    approve(w, sr.fingerprint(), BUNDLED_SETUP);
  }

  /** An administrator approves the keys whose fingerprint they compared with the worker's log. */
  public void approve(WorkerRow w, String fingerprint, String actor) {
    ServerRuns now = describe(w);
    if (!NEEDS_APPROVAL.equals(now.state())) {
      throw APPROVED.equals(now.state())
          ? ApiException.invalidState("Runs of the Pentaho Server are already approved on " + w.workerId() + ".")
          : ApiException.invalidState(now.reason());
    }
    if (!normal(fingerprint).equals(normal(now.fingerprint()))) {
      audit.warn("server-runs approval refused worker={} actor={}: the fingerprint doesn't match", w.workerId(), actor);
      throw new ApiException(HttpStatus.CONFLICT, "fingerprint_mismatch", "This isn't the fingerprint of "
          + w.workerId() + "'s keys. Compare it again with the one in the worker's log; if it differs there too, "
          + "the worker's keys changed.");
    }
    Instant at = clock.instant();
    repo.setServerRunsApproval(w.workerId(), json.writeValueAsString(
        new Approval(now.fingerprint(), w.advertisedUrl(), labels(w.labelsJson()), actor, at)));
    repo.insertEvent(w.workerId(), at, w.state(), w.state(), "server runs approved", actor);
    audit.info("server-runs approved worker={} fingerprint={} url={} actor={}", w.workerId(), now.fingerprint(),
        w.advertisedUrl(), actor);
  }

  /** Ends the approval, if there is one: an administrator's choice, or because something it was given for changed. */
  public boolean end(WorkerRow w, String why, String actor) {
    if (repo.findServerRuns(w.workerId()).approvalJson() == null) {
      return false;
    }
    repo.setServerRunsApproval(w.workerId(), null);
    repo.insertEvent(w.workerId(), clock.instant(), w.state(), w.state(), "server runs approval ended: " + why, actor);
    audit.info("server-runs approval ended worker={} actor={}: {}", w.workerId(), actor, why);
    return true;
  }

  /** A literal loopback address, not a name: the bundled worker listens on this machine only. */
  static boolean loopbackAddress(String url) {
    try {
      String host = URI.create(url).getHost();
      if (host == null || !host.matches("[0-9.]+|\\[[0-9a-fA-F:]+\\]")) {
        return false;
      }
      return InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress();
    } catch (Exception e) {
      return false;
    }
  }

  /** https, or loopback (the worker on the same machine). */
  static boolean secure(String url) {
    try {
      URI u = URI.create(url);
      if ("https".equalsIgnoreCase(u.getScheme())) {
        return true;
      }
      String host = u.getHost();
      if (host == null) {
        return false;
      }
      if (host.equalsIgnoreCase("localhost")) {
        return true;
      }
      // Only a literal address: a name could resolve elsewhere later.
      if (!host.matches("[0-9.]+|\\[?[0-9a-fA-F:]+\\]?")) {
        return false;
      }
      return InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress();
    } catch (Exception e) {
      return false;
    }
  }

  private Approval read(String s) {
    return s == null ? null : json.readValue(s, Approval.class);
  }

  private Map<String, String> labels(String s) {
    return s == null ? new TreeMap<>() : new TreeMap<>(json.readValue(s, LABELS));
  }

  private static String normal(String fingerprint) {
    return fingerprint == null ? "" : fingerprint.replaceAll("[\\s:-]", "").toLowerCase(Locale.ROOT);
  }
}
