package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.api.Dtos.Environment;
import io.github.rmansoor.tray.api.Dtos.Heartbeat;
import io.github.rmansoor.tray.api.Dtos.HeartbeatAck;
import io.github.rmansoor.tray.api.Dtos.Lease;
import io.github.rmansoor.tray.api.Dtos.Registration;
import io.github.rmansoor.tray.api.Dtos.ServerRuns;
import io.github.rmansoor.tray.api.Dtos.Slots;
import io.github.rmansoor.tray.api.Dtos.StillGoing;
import io.github.rmansoor.tray.api.Dtos.Worker;
import io.github.rmansoor.tray.api.Dtos.WorkerDetail;
import io.github.rmansoor.tray.api.Dtos.WorkerEvent;
import io.github.rmansoor.tray.api.Dtos.WorkerPlugin;
import io.github.rmansoor.tray.api.Dtos.WorkerRestInfo;
import io.github.rmansoor.tray.api.Dtos.Metrics;
import io.github.rmansoor.tray.api.Dtos.WorkerSnapshot;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.metrics.MetricService;
import io.github.rmansoor.tray.jobs.CarteLogin;
import io.github.rmansoor.tray.jobs.JobRepository;
import io.github.rmansoor.tray.jobs.JobState;
import io.github.rmansoor.tray.runs.RunService;
import io.github.rmansoor.tray.runs.RunState;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The worker registry: registration, heartbeats, deregistration and admin reads. */
@Service
public class RegistryService {

  private final MetricService metrics;
  private final CarteLogin login;
  private final io.github.rmansoor.tray.history.PipelineHistory history;

  /** Audit trail of register, deregister and remove, with the actor. */
  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private static final TypeReference<Map<String, String>> LABELS = new TypeReference<>() {};

  private final WorkerRepository repo;
  private final AdvertisedUrlPolicy urlPolicy;
  private final WorkerSecrets secrets;
  private final TrayProperties props;
  private final Clock clock;
  private final JsonMapper json;
  private final JobRepository jobs;
  private final RunService runs;
  private final ServerRunApprovals serverRuns;

  private final ApplicationEventPublisher events;

  /** A heartbeat said that slots became free (CWDI-341): the next jobs need not wait for the next dispatch pass. */
  public record SlotsFreed(String workerId) {}

  private final WorkerRest rest;

  private final WorkerRestarts restarts;
  private final io.github.rmansoor.tray.plugins.PluginSync pluginSync;
  private final OutOfMemoryAttribution oom;

  public RegistryService(
      WorkerRepository repo, AdvertisedUrlPolicy urlPolicy, WorkerSecrets secrets, TrayProperties props, Clock clock,
      JsonMapper json, JobRepository jobs, RunService runs, MetricService metrics, CarteLogin login,
      ApplicationEventPublisher events, ServerRunApprovals serverRuns,
      io.github.rmansoor.tray.history.PipelineHistory history, WorkerRest rest, WorkerRestarts restarts,
      OutOfMemoryAttribution oom, io.github.rmansoor.tray.plugins.PluginSync pluginSync) {
    this.pluginSync = pluginSync;
    this.restarts = restarts;
    this.oom = oom;
    this.serverRuns = serverRuns;
    this.rest = rest;
    this.history = history;
    this.events = events;
    this.login = login;
    this.metrics = metrics;
    this.jobs = jobs;
    this.runs = runs;
    this.repo = repo;
    this.urlPolicy = urlPolicy;
    this.secrets = secrets;
    this.props = props;
    this.clock = clock;
    this.json = json;
  }

  /**
   * Registers a worker, or re-registers it with the same id (upsert): a restart keeps its history.
   *
   * <p>Each worker has its own secret. The first registration of an id (or the first after an admin reset)
   * stores the secret the worker sent, or issues a new one in the lease. Re-registering an id that has a secret
   * requires that secret, so holding the shared registration token isn't enough to take over another worker.
   *
   * <p>{@code fromThisMachine}: the worker called from this machine with no proxy in between, which the worker installed
   * with the server needs to be approved by Tray itself.
   */
  @Transactional
  public Lease register(Registration r, String presentedSecret, boolean privateLink, boolean fromThisMachine) {
    urlPolicy.check(r.advertisedUrl());
    RunKeys.Pair offered = RunKeys.check(r.runKeys()); // refused before anything is stored
    if (offered != null && !privateLink) {
      audit.warn("worker={} registered over plain http: its keys for runs of the Pentaho Server don't count", r.workerId());
    }
    RunKeys.Pair runKeys = privateLink ? offered : null;
    Instant now = clock.instant();
    WorkerRow existing = repo.findForUpdate(r.workerId()).orElse(null);
    String storedHash = existing == null ? null : repo.findSecretHash(r.workerId());
    if (storedHash != null && !secrets.matches(presentedSecret, storedHash)) {
      audit.warn("register refused worker={} url={}: wrong or missing worker secret", r.workerId(), r.advertisedUrl());
      throw ApiException.workerSecret(r.workerId(), presentedSecret == null);
    }
    String issuedSecret = null;
    String newHash = storedHash;
    if (storedHash == null && presentedSecret != null && existing != null
        && secrets.matches(presentedSecret, repo.findRevokedSecretHash(r.workerId()))) {
      // The secret an admin reset: never accept it back. Issue a fresh one; the worker saves it.
      audit.info("register worker={} presented its revoked secret; issuing a new one", r.workerId());
      presentedSecret = null;
    }
    if (storedHash == null) {
      if (presentedSecret != null && !secrets.acceptable(presentedSecret)) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
            "A worker secret must be " + WorkerSecrets.MIN_LENGTH + " to " + WorkerSecrets.MAX_LENGTH + " characters.");
      }
      String secret = presentedSecret != null ? presentedSecret : secrets.generate();
      issuedSecret = presentedSecret != null ? null : secret;
      newHash = secrets.checkValue(secret);
    }

    boolean approved = existing != null ? existing.approved() || !props.approvalRequired() : !props.approvalRequired();
    WorkerState desired = existing != null ? existing.desiredState() : WorkerState.ONLINE;
    WorkerState state = approved ? desired : WorkerState.PENDING;

    WorkerRow row = new WorkerRow(
        r.workerId(), r.name(), r.advertisedUrl(), r.pdiVersion(), r.javaVersion(), r.os(), r.cpuCores(),
        r.maxHeapBytes(), r.slots(), writeLabels(r.labels()), state, desired, approved, false, r.startedAt(),
        now, null, now.plus(props.lease()), -1, null, writeCapabilities(r.capabilities()), writePlugins(r.plugins()));

    if (existing == null) {
      try {
        repo.insert(row);
      } catch (DuplicateKeyException race) {
        // Another registration for the same id won the insert. Don't overwrite it: that caller holds its secret.
        throw ApiException.invalidState("Worker " + r.workerId() + " was registered at the same moment; retry.");
      }
      repo.insertEvent(r.workerId(), now, null, state, "registered", "worker");
    } else {
      repo.update(row);
      repo.setSelfDrained(r.workerId(), false); // it is back; an admin's drain is in desiredState and stays
      repo.insertEvent(r.workerId(), now, existing.state(), state, "re-registered", "worker");
      // The same process registers again after Tray forgot it, with its runs still going. A new one has none of them.
      if (existing.startedAt() != null && existing.startedAt().toEpochMilli() != r.startedAt().toEpochMilli()) {
        runs.workerRestarted(r.workerId(), r.startedAt(), now);
      }
      // CWDI-459: only from a worker that proved its own secret, so nobody else can end or label its restart
      if (storedHash != null) {
        restarts.registered(r.workerId(), r.restart(), now);
      }
      // CWDI-451: the same, so nobody else can relabel its runs
      if (r.lastExit() != null) {
        if (storedHash != null) {
          oom.attribute(r.workerId(), r.lastExit(), existing.startedAt(), now);
        } else {
          audit.warn("worker={} reported how its last process ended without a secret Tray knows: ignored", r.workerId());
        }
      }
    }
    if (!java.util.Objects.equals(newHash, storedHash)) {
      repo.setSecretHash(r.workerId(), newHash);
    }
    serverRuns.registered(row, runKeys);
    serverRuns.approveBundled(row, fromThisMachine);
    secrets.proved(r.workerId(), issuedSecret != null ? issuedSecret : presentedSecret);
    audit.info("register worker={} name={} url={} state={}{}", r.workerId(), r.name(), r.advertisedUrl(), state,
        storedHash == null ? (issuedSecret != null ? " secret=issued" : " secret=worker-chosen") : "");
    if (!row.can(SIGNED_DISPATCH)) {
      String problem = login.problem(row);
      if (problem == null) {
        audit.warn("worker={} can't check Tray's signature (its Tray plugin is older than CWDI-217): Tray will call it "
            + "with the shared Carte account", r.workerId());
      } else {
        audit.warn("worker={} can't be sent jobs. {}", r.workerId(), problem);
      }
    }
    return new Lease(r.workerId(), state, props.leaseSeconds(), props.heartbeatSeconds(), issuedSecret);
  }

  /**
   * Records a heartbeat and renews the lease. A worker Tray doesn't know, or one that went OFFLINE or
   * DEREGISTERED, gets 404 and registers again. A beat whose seq isn't newer than the last accepted
   * one is dropped, but still answered.
   */
  @Transactional
  public HeartbeatAck heartbeat(String workerId, Heartbeat hb, String presentedSecret) {
    Instant now = clock.instant();
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    checkSecret(workerId, presentedSecret);
    if (!w.state().isLive()) {
      throw ApiException.unknownWorker(workerId);
    }
    if (hb.seq() <= w.lastSeq()) {
      return ack(w.state(), w.desiredState(), w.lastSeq());
    }

    WorkerState state = w.state();
    if (state == WorkerState.STALE) {
      state = w.approved() ? placeable(w) : WorkerState.PENDING;
      repo.insertEvent(workerId, now, WorkerState.STALE, state, "heartbeat resumed", "worker");
    }
    boolean freed = slotsFreed(w, hb);
    // Before the run reports move the jobs, so a job that ends in this beat gets the figures taken at its end (CWDI-333)
    history.sample(workerId, hb.metrics(), now);
    runs.record(workerId, hb.runs(), w.can(ServerRunApprovals.SERVER_RUNS_ONLY), now);
    metrics.record(workerId, hb.metrics(), now);
    WorkerSnapshot snapshot = new WorkerSnapshot(now, hb.metrics(), runs.activeCount(workerId));
    repo.update(new WorkerRow(
        w.workerId(), w.name(), w.advertisedUrl(), w.pdiVersion(), w.javaVersion(), w.os(), w.cpuCores(),
        w.maxHeap(), w.slots(), w.labelsJson(), state, w.desiredState(), w.approved(), w.legacy(), w.startedAt(),
        w.registeredAt(), now, now.plus(props.lease()), hb.seq(), json.writeValueAsString(snapshot), w.capabilities(),
        w.pluginsJson()));
    if (freed) {
      events.publishEvent(new SlotsFreed(workerId)); // heard once this heartbeat is committed
    }
    // CWDI-366: how its plugin update goes, and what it is to have
    io.github.rmansoor.tray.plugins.PluginSync.Directive plugins = null;
    if (state != WorkerState.PENDING) {
      var r = hb.pluginSync();
      pluginSync.afterHeartbeat(workerId, r == null ? null
          : new io.github.rmansoor.tray.plugins.PluginSync.Report(r.wantedId(), r.state(), r.message(), r.waitingRuns()));
      plugins = pluginSync.directive(workerId);
    }
    return ack(state, w.desiredState(), hb.seq(), plugins);
  }

  /** A run in the heartbeat has ended, or fewer slots are busy than in the last one. */
  private boolean slotsFreed(WorkerRow w, Heartbeat hb) {
    if (hb.runs() != null && hb.runs().stream().anyMatch(d -> RunState.fromCarte(d.status(), d.error()).isFinal())) {
      return true;
    }
    if (w.snapshotJson() == null || hb.metrics() == null || hb.metrics().slotsInUse() == null) {
      return false;
    }
    WorkerSnapshot before = json.readValue(w.snapshotJson(), WorkerSnapshot.class);
    return before.metrics() != null && before.metrics().slotsInUse() != null
        && hb.metrics().slotsInUse() < before.metrics().slotsInUse();
  }

  /**
   * A PDI 9.x / 10.0 Carte registering through its {@code <masters>} entry (CWDI-180). It is recorded as a legacy
   * worker: no secret, no lease (it sends no heartbeats, so the reaper leaves it alone), no slots (it has no Tray
   * plugin, so no job is ever placed on it) and no live figures. Registering again, as old Cartes do at each start,
   * updates the address. Approval mode applies as for any worker. Refused when the id belongs to a non-legacy worker.
   */
  @Transactional
  public Worker registerLegacy(String workerId, String name, String advertisedUrl) {
    urlPolicy.check(advertisedUrl);
    Instant now = clock.instant();
    WorkerRow existing = repo.findForUpdate(workerId).orElse(null);
    if (existing != null && !existing.legacy()) {
      throw ApiException.invalidState("Worker id " + workerId + " belongs to a worker with the Tray plugin.");
    }
    boolean approved = existing != null ? existing.approved() || !props.approvalRequired() : !props.approvalRequired();
    WorkerState desired = existing != null ? existing.desiredState() : WorkerState.ONLINE;
    WorkerState state = approved ? desired : WorkerState.PENDING;
    WorkerRow row = new WorkerRow(workerId, name, advertisedUrl, "unknown", null, null, 1, null, 0, writeLabels(null),
        state, desired, approved, true, null, now, null, null, -1, null, null);
    if (existing == null) {
      try {
        repo.insert(row);
      } catch (DuplicateKeyException race) {
        throw ApiException.invalidState("Worker " + workerId + " was registered at the same moment; retry.");
      }
      repo.insertEvent(workerId, now, null, state, "registered (legacy)", "worker");
    } else {
      repo.update(row);
      repo.insertEvent(workerId, now, existing.state(), state, "re-registered (legacy)", "worker");
    }
    audit.info("register legacy worker={} name={} url={} state={}", workerId, name, advertisedUrl, state);
    return toWorker(row);
  }

  /**
   * A legacy worker answered its status poll (CWDI-180): it counts as a heartbeat. The lease is renewed, the figures
   * and OS updated, and a STALE or OFFLINE worker comes back to the state an admin wants (or PENDING, unapproved).
   * Ignored for workers that are gone, deregistered or not legacy.
   */
  @Transactional
  public void legacyStatus(String workerId, io.github.rmansoor.tray.legacy.CarteServerStatus s) {
    WorkerRow w = repo.findForUpdate(workerId).orElse(null);
    if (w == null || !w.legacy() || w.state() == WorkerState.DEREGISTERED) {
      return;
    }
    Instant now = clock.instant();
    WorkerState state = w.state();
    if (state == WorkerState.STALE || state == WorkerState.OFFLINE) {
      state = w.approved() ? w.desiredState() : WorkerState.PENDING;
      repo.insertEvent(workerId, now, w.state(), state, "status poll answered", "poller");
    }
    long heapMax = Math.max(0, s.memoryTotal());
    Long maxHeap = heapMax > 0 ? Long.valueOf(heapMax) : w.maxHeap(); // stays null when neither is known
    long heapUsed = s.memoryTotal() >= 0 && s.memoryFree() >= 0 ? Math.max(0, s.memoryTotal() - s.memoryFree()) : 0;
    Metrics m = new Metrics(heapUsed, heapMax, s.cpuProcessNanos() >= 0 ? s.cpuProcessNanos() / 1_000_000 : null,
        s.loadAverage() >= 0 ? s.loadAverage() : null, Math.max(0, s.threadCount()), Math.max(0, s.uptimeMs()), 0);
    WorkerSnapshot snapshot = new WorkerSnapshot(now, m, s.running());
    repo.update(new WorkerRow(
        w.workerId(), w.name(), w.advertisedUrl(), w.pdiVersion(), w.javaVersion(), s.os() != null ? s.os() : w.os(),
        s.cpuCores() > 0 ? s.cpuCores() : w.cpuCores(), maxHeap, w.slots(), w.labelsJson(),
        state, w.desiredState(), w.approved(), true, w.startedAt(), w.registeredAt(), now, now.plus(props.lease()),
        w.lastSeq(), json.writeValueAsString(snapshot), w.capabilities(), w.pluginsJson()));
  }

  /** Clean deregistration by the worker itself, on shutdown or stopCarte. Repeating it is harmless. */
  @Transactional
  public void deregister(String workerId, String presentedSecret) {
    Instant now = clock.instant();
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    checkSecret(workerId, presentedSecret);
    if (w.state() == WorkerState.DEREGISTERED) {
      return;
    }
    repo.update(new WorkerRow(
        w.workerId(), w.name(), w.advertisedUrl(), w.pdiVersion(), w.javaVersion(), w.os(), w.cpuCores(),
        w.maxHeap(), w.slots(), w.labelsJson(), WorkerState.DEREGISTERED, w.desiredState(), w.approved(),
        w.legacy(), w.startedAt(), w.registeredAt(), w.lastHeartbeatAt(), null, w.lastSeq(), w.snapshotJson(),
        w.capabilities(), w.pluginsJson()));
    repo.insertEvent(workerId, now, w.state(), WorkerState.DEREGISTERED, "deregistered", "worker");
    audit.info("deregister worker={} actor=worker", workerId);
  }

  /**
   * Admin: end a worker's rest after failed runs, and its failure count (CWDI-335), so it gets runs again now. Allowed
   * in any state but unknown; a worker that isn't resting is answered as it is.
   */
  @Transactional
  public Worker clearRest(String workerId, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    rest.clear(workerId, actor);
    return toWorker(w);
  }

  /**
   * Admin reset of a worker's secret, for a rebuilt machine, a pod that lost its volume, or a leaked secret. The old
   * secret is revoked: presenting it again gets a freshly issued secret, never the old one back. Until the worker
   * registers again its heartbeats get 404, which makes it do so.
   */
  @Transactional
  public void resetSecret(String workerId, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    repo.revokeSecret(workerId);
    repo.insertEvent(workerId, clock.instant(), w.state(), w.state(), "secret reset", actor);
    serverRuns.end(w, "its secret was reset", actor);
    audit.info("reset-secret worker={} actor={}", workerId, actor);
  }

  /**
   * Heartbeats and deregistration need the worker's secret. A worker whose secret an admin reset gets 404, so it
   * registers again and receives a new one.
   */
  /** Refuses a call that doesn't carry this worker's secret (401/403), as for its heartbeats (CWDI-366 downloads). */
  public void checkWorkerSecret(String workerId, String presentedSecret) {
    checkSecret(workerId, presentedSecret);
  }

  private void checkSecret(String workerId, String presentedSecret) {
    String storedHash = repo.findSecretHash(workerId);
    if (storedHash == null) {
      throw ApiException.unknownWorker(workerId);
    }
    if (!secrets.matches(presentedSecret, storedHash)) {
      audit.warn("refused call for worker={}: wrong or missing worker secret", workerId);
      throw ApiException.workerSecret(workerId, presentedSecret == null);
    }
    secrets.proved(workerId, presentedSecret);
  }

  /**
   * Admin drain (CWDI-177): Tray stops placing jobs on the worker, which finishes what it runs. An ONLINE worker is
   * DRAINING at once; a STALE one becomes DRAINING when its heartbeats resume. Its heartbeat acks carry
   * {@code desiredState: DRAINING}, and registering again keeps it drained. Draining a drained worker changes nothing.
   */
  @Transactional
  public Worker drain(String workerId, String actor) {
    return setDesired(workerId, WorkerState.DRAINING, "drained by admin", actor);
  }

  /**
   * The worker drains itself before it shuts down (CWDI-181), so it can finish its runs and get no new ones. It needs
   * the worker's own secret, so it only works for the worker itself. This is kept apart from what an admin wants:
   * registering again ends it, while an admin's drain stays. It never touches the approval: an unapproved worker stays
   * PENDING, and is DRAINING, not ONLINE, if an admin approves it now. Repeating it changes nothing.
   */
  @Transactional
  public Worker drainSelf(String workerId, String presentedSecret) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    checkSecret(workerId, presentedSecret);
    if (!w.state().isLive()) {
      throw ApiException.unknownWorker(workerId);
    }
    if (repo.isSelfDrained(workerId)) {
      return toWorker(w);
    }
    markShuttingDown(w, "shutting down: drained itself", "worker");
    audit.info("drain worker={} actor=worker", workerId);
    return toWorker(repo.find(workerId).orElseThrow());
  }

  /**
   * The worker refused a job because it is shutting down, so its own drain may not have reached Tray: treat it as if it
   * had ({@link #drainSelf}), or placement would keep choosing it. Registering again ends this too.
   *
   * @param registeredAt the worker's registration when the job was sent; if it has registered since, the answer is
   *     about its earlier life and nothing changes
   */
  @Transactional
  public void refusedWhileShuttingDown(String workerId, Instant registeredAt) {
    WorkerRow w = repo.findForUpdate(workerId).orElse(null);
    if (w == null || !w.state().isLive() || !w.registeredAt().equals(registeredAt) || repo.isSelfDrained(workerId)) {
      return;
    }
    markShuttingDown(w, "shutting down: it refused a job, so Tray drained it", "tray");
    audit.info("drain worker={} actor=tray: inferred, it refused a job because it is shutting down", workerId);
  }

  private void markShuttingDown(WorkerRow w, String reason, String actor) {
    repo.setSelfDrained(w.workerId(), true);
    WorkerState state = w.state() == WorkerState.ONLINE ? WorkerState.DRAINING : w.state();
    repo.setStates(w.workerId(), state, w.desiredState());
    repo.insertEvent(w.workerId(), clock.instant(), w.state(), state, reason, actor);
  }

  /** What an approved worker that is up should be: DRAINING if an admin or the worker itself drained it. */
  private WorkerState placeable(WorkerRow w) {
    return repo.isSelfDrained(w.workerId()) ? WorkerState.DRAINING : w.desiredState();
  }

  /**
   * Admin resume: the reverse of {@link #drain}; Tray places jobs on the worker again. It can't undo a worker's own
   * drain: that worker is shutting down. If an admin drained it too, that drain ends, for when it registers again.
   */
  @Transactional
  public Worker resume(String workerId, String actor) {
    return setDesired(workerId, WorkerState.ONLINE, "resumed by admin", actor);
  }

  private Worker setDesired(String workerId, WorkerState desired, String reason, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    if (w.state() == WorkerState.PENDING || !w.state().isLive()) {
      throw ApiException.invalidState("Only ONLINE, DRAINING or STALE workers can be drained or resumed; " + workerId
          + " is " + w.state() + (w.state() == WorkerState.PENDING ? " (approve it first)." : "."));
    }
    boolean leaving = repo.isSelfDrained(workerId);
    if (leaving && desired == WorkerState.ONLINE && w.desiredState() == WorkerState.ONLINE) {
      throw ApiException.invalidState("Worker " + workerId + " is shutting down: it drained itself and takes jobs again "
          + "when it registers again.");
    }
    // A STALE worker keeps STALE until it beats again; the heartbeat then moves it to the desired state.
    WorkerState state = w.state() == WorkerState.STALE ? WorkerState.STALE : leaving ? WorkerState.DRAINING : desired;
    if (w.desiredState() == desired && w.state() == state) {
      return toWorker(w);
    }
    repo.setStates(workerId, state, desired);
    repo.insertEvent(workerId, clock.instant(), w.state(), state, reason, actor);
    audit.info("{} worker={} actor={}", desired == WorkerState.DRAINING ? "drain" : "resume", workerId, actor);
    return toWorker(repo.find(workerId).orElseThrow());
  }

  /**
   * Admin approval (CWDI-179). A PENDING worker becomes ONLINE (or DRAINING, if an admin drained it before) and Tray
   * may place jobs on it. An unapproved worker that is OFFLINE or DEREGISTERED is approved for when it registers
   * again. Approving an approved worker changes nothing.
   */
  @Transactional
  public Worker approve(String workerId, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    if (w.approved()) {
      return toWorker(w);
    }
    WorkerState state = w.state() == WorkerState.PENDING ? placeable(w) : w.state();
    repo.approve(workerId, state);
    repo.insertEvent(workerId, clock.instant(), w.state(), state, "approved by admin", actor);
    audit.info("approve worker={} actor={}", workerId, actor);
    return toWorker(repo.find(workerId).orElseThrow());
  }

  /**
   * Admin removal of an OFFLINE or DEREGISTERED worker and its history, or rejection of a PENDING one. A rejected
   * worker that keeps running registers again and waits in PENDING once more.
   */
  @Transactional
  public void forceRemove(String workerId, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    if (w.state() != WorkerState.OFFLINE && w.state() != WorkerState.DEREGISTERED && w.state() != WorkerState.PENDING) {
      throw ApiException.invalidState(
          "Only PENDING, OFFLINE or DEREGISTERED workers can be removed; " + workerId + " is " + w.state() + ".");
    }
    repo.delete(workerId);
    audit.info("remove worker={} actor={}", workerId, actor);
  }

  @Transactional(readOnly = true)
  public List<Worker> list(Collection<WorkerState> states, Collection<String> labelFilters, String q) {
    Map<String, String> wanted = parseLabelFilters(labelFilters);
    String needle = q == null || q.isBlank() ? null : q.toLowerCase(Locale.ROOT);
    return repo.findAll().stream()
        .filter(w -> states == null || states.isEmpty() || states.contains(w.state()))
        .map(this::toWorker)
        .filter(w -> w.labels().entrySet().containsAll(wanted.entrySet()))
        .filter(w -> needle == null
            || w.name().toLowerCase(Locale.ROOT).contains(needle)
            || w.workerId().toLowerCase(Locale.ROOT).contains(needle)
            || w.advertisedUrl().toLowerCase(Locale.ROOT).contains(needle))
        .toList();
  }

  @Transactional(readOnly = true)
  public WorkerDetail get(String workerId) {
    WorkerRow w = repo.find(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    List<WorkerEvent> events = repo.findEvents(workerId).stream()
        .map(e -> new WorkerEvent(e.at(), e.fromState(), e.toState(), e.reason(), e.actor()))
        .toList();
    return new WorkerDetail(toWorker(w), events);
  }

  @Transactional(readOnly = true)
  public Environment environment() {
    Instant now = clock.instant();
    List<WorkerRow> all = repo.findAll();
    Map<WorkerState, Integer> counts = new EnumMap<>(WorkerState.class);
    for (WorkerState s : WorkerState.values()) {
      counts.put(s, 0);
    }
    int inUse = 0;
    int total = 0;
    Instant oldest = null;
    for (WorkerRow w : all) {
      counts.merge(w.state(), 1, Integer::sum);
      if (w.state().isServing()) {
        total += w.slots();
        WorkerSnapshot s = readSnapshot(w.snapshotJson());
        inUse += s == null ? 0 : s.metrics().slotsInUse();
      }
      if (Set.of(WorkerState.ONLINE, WorkerState.DRAINING, WorkerState.STALE).contains(w.state())
          && (oldest == null || w.lastSeenAt().isBefore(oldest))) {
        oldest = w.lastSeenAt();
      }
    }
    Long oldestAge = oldest == null ? null : Math.max(0, Duration.between(oldest, now).toSeconds());
    return new Environment(
        now, counts, new Slots(inUse, total), jobs.countInState(JobState.QUEUED),
        runs.totalsSince(now.minus(java.time.Duration.ofHours(24))), oldestAge,
        props.approvalRequired());
  }

  private HeartbeatAck ack(WorkerState state, WorkerState desired, long acceptedSeq) {
    return ack(state, desired, acceptedSeq, null);
  }

  private HeartbeatAck ack(WorkerState state, WorkerState desired, long acceptedSeq,
      io.github.rmansoor.tray.plugins.PluginSync.Directive plugins) {
    WorkerState desiredState = state == WorkerState.PENDING ? null : desired;
    return new HeartbeatAck(state, desiredState, props.leaseSeconds(), props.heartbeatSeconds(), acceptedSeq, plugins);
  }

  /** Tray signs its calls to a worker whose plugin can check the signature (CWDI-217). */
  public static final String SIGNED_DISPATCH = "signed-dispatch";
  /** The worker serves its runs' logs through a signed call (CWDI-230). */
  public static final String RUN_LOG = "run-log";
  /** The worker serves its runs' steps, entries and layout through a signed call (CWDI-247). */
  public static final String RUN_DETAILS = "run-details";
  /** The worker stops, pauses and resumes a run through a signed call, and says how the run is then (CWDI-247). */
  public static final String RUN_CONTROL = "run-control";
  /** The worker runs a transformation and streams one step's rows back through a signed call (CWDI-332). */
  public static final String ROWS = "rows";
  /**
   * The worker streams the lines of a run's log when the dispatch asks ({@code keepLog}), as {@code logline} events
   * (CWDI-651).
   */
  public static final String LOG_STREAM = "log-stream";
  /** The worker restarts in place, or says it is there, through a signed call (CWDI-459). */
  public static final String WORKER_RESTART = "worker-restart";
  /**
   * Known with signed dispatch. {@code plugin-sync} (CWDI-366): the worker keeps its plugins in step with its wanted
   * set; Tray makes no call to it, but only a worker plugin that signs is new enough to do it.
   */
  private static final List<String> NEED_SIGNED_CALLS = List.of(RUN_LOG, RUN_DETAILS, RUN_CONTROL, ROWS,
      ServerRunApprovals.SERVER_RUNS_ONLY, WORKER_RESTART, io.github.rmansoor.tray.plugins.PluginSync.CAPABILITY,
      LOG_STREAM);

  /** Known capabilities only, in a stable order, comma-separated; null for none. */
  static String writeCapabilities(List<String> capabilities) {
    if (capabilities == null || !capabilities.contains(SIGNED_DISPATCH)) {
      return null;
    }
    StringBuilder known = new StringBuilder(SIGNED_DISPATCH);
    NEED_SIGNED_CALLS.stream().filter(capabilities::contains).forEach(c -> known.append(',').append(c));
    return known.toString();
  }

  private static List<String> readCapabilities(String stored) {
    return stored == null || stored.isBlank() ? List.of() : List.of(stored.split(","));
  }

  Worker toWorker(WorkerRow w) {
    return new Worker(
        w.workerId(), w.name(), w.advertisedUrl(), w.state(), w.legacy(), w.pdiVersion(), w.javaVersion(), w.os(),
        w.cpuCores(), w.maxHeap(), w.slots(), readLabels(w.labelsJson()), readCapabilities(w.capabilities()),
        readPlugins(w.pluginsJson()), w.startedAt(), w.registeredAt(),
        w.lastHeartbeatAt(), w.leaseExpiresAt(), props.heartbeatSeconds(),
        w.state().isLive() ? readSnapshot(w.snapshotJson()) : null,
        // Legacy workers never get jobs, whatever the settings.
        w.legacy() || w.state() == WorkerState.DEREGISTERED ? null : login.problem(w),
        shuttingDown(w) ? true : null,
        w.state().isLive() ? rest.rest(w.workerId())
            .map(r -> new WorkerRestInfo(r.until(), r.failures(), r.lastFailure())).orElse(null) : null,
        w.legacy() ? null : serverRuns.describe(w),
        w.legacy() ? null : restarts.describe(w.workerId()));
  }

  /** An administrator approves runs of the Pentaho Server on a worker, for the keys with this fingerprint. */
  @Transactional
  public Worker approveServerRuns(String workerId, String fingerprint, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    serverRuns.approve(w, fingerprint, actor);
    return toWorker(w);
  }

  /** An administrator ends the approval of server runs on a worker. */
  @Transactional
  public Worker endServerRuns(String workerId, String actor) {
    WorkerRow w = repo.findForUpdate(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    serverRuns.end(w, "an administrator ended it", actor);
    return toWorker(w);
  }

  /**
   * The worker as {@link #endServerRuns} answered, with its server runs still going (CWDI-384). Called once that has
   * committed: a dispatch at the same moment is then either in this list or refused for the ended approval.
   */
  public Worker withServerRunsStillGoing(Worker w) {
    if (w.serverRuns() == null) {
      return w;
    }
    List<JobRepository.JobRow> rows = jobs.serverRunsGoingOn(w.workerId(), ServerRuns.STILL_GOING_MAX + 1);
    boolean more = rows.size() > ServerRuns.STILL_GOING_MAX;
    List<StillGoing> going = rows.stream().limit(ServerRuns.STILL_GOING_MAX).map(r -> new StillGoing(r.jobId(),
        r.server() == null ? null : r.server().runId(), r.name(),
        r.owner() != null ? r.owner() : r.server() == null ? null : r.server().requestedBy(),
        r.state().name().toLowerCase(java.util.Locale.ROOT),
        r.state() == io.github.rmansoor.tray.jobs.JobState.RUNNING && r.startedAt() != null ? r.startedAt() : r.dispatchedAt()))
        .toList();
    if (!going.isEmpty()) {
      audit.info("server-runs approval ended worker={}: {}{} server runs still going", w.workerId(), going.size(), more ? "+" : "");
    }
    return new Worker(w.workerId(), w.name(), w.advertisedUrl(), w.state(), w.legacy(), w.pdiVersion(), w.javaVersion(),
        w.os(), w.cpuCores(), w.maxHeapBytes(), w.slots(), w.labels(), w.capabilities(), w.plugins(), w.startedAt(),
        w.registeredAt(), w.lastHeartbeatAt(), w.leaseExpiresAt(), w.heartbeatSeconds(), w.snapshot(), w.dispatchProblem(),
        w.shuttingDown(), w.resting(), w.serverRuns().withStillGoing(going, more), w.restart());
  }

  /** The worker drained itself and hasn't registered again; an ONLINE worker never has, so it costs no lookup. */
  private boolean shuttingDown(WorkerRow w) {
    return w.state().isLive() && w.state() != WorkerState.ONLINE && repo.isSelfDrained(w.workerId());
  }

  private static Map<String, String> parseLabelFilters(Collection<String> filters) {
    Map<String, String> wanted = new LinkedHashMap<>();
    if (filters == null) {
      return wanted;
    }
    for (String f : filters) {
      int eq = f.indexOf('=');
      if (eq <= 0) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "label filters look like key=value");
      }
      wanted.put(f.substring(0, eq), f.substring(eq + 1));
    }
    return wanted;
  }

  /** The reported plugins as stored, or null when the worker reported none (CWDI-364). */
  private String writePlugins(List<WorkerPlugin> plugins) {
    return plugins == null ? null : json.writeValueAsString(plugins);
  }

  /** Null for none, and for a stored value Tray can't read back: shown as "not reported", never an error. */
  private List<WorkerPlugin> readPlugins(String stored) {
    if (stored == null) {
      return null;
    }
    try {
      return List.of(json.readValue(stored, WorkerPlugin[].class));
    } catch (RuntimeException e) {
      return null;
    }
  }

  private String writeLabels(Map<String, String> labels) {
    return json.writeValueAsString(labels == null ? Map.of() : labels);
  }

  private Map<String, String> readLabels(String s) {
    return s == null || s.isBlank() ? Map.of() : json.readValue(s, LABELS);
  }

  private WorkerSnapshot readSnapshot(String s) {
    return s == null ? null : json.readValue(s, WorkerSnapshot.class);
  }
}
