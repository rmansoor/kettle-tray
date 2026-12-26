package io.github.rmansoor.tray.runs;

import io.github.rmansoor.tray.api.Dtos.RunDelta;
import io.github.rmansoor.tray.api.Dtos.RunPage;
import io.github.rmansoor.tray.api.Dtos.RunTotals;
import io.github.rmansoor.tray.api.Dtos.TrayRun;
import io.github.rmansoor.tray.jobs.JobSupervisor;
import io.github.rmansoor.tray.jobs.Why;
import io.github.rmansoor.tray.jobs.JobTracker;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.runs.RunRepository.Filter;
import io.github.rmansoor.tray.runs.RunRepository.Position;
import io.github.rmansoor.tray.runs.RunRepository.RunRow;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Run history from heartbeats (CWDI-175). */
@Service
public class RunService {

  private static final Logger log = LoggerFactory.getLogger(RunService.class);
  static final int MAX_ERROR = 4000;

  private final RunRepository repo;
  private final JobTracker tracker;
  private final KeptLogs kept;

  public RunService(RunRepository repo, JobTracker tracker, KeptLogs kept) {
    this.kept = kept;
    this.repo = repo;
    this.tracker = tracker;
  }

  /**
   * Stores the runs one heartbeat reports, in the heartbeat's transaction. A malformed entry is skipped and logged:
   * the heartbeat itself still counts, so a worker never loses its lease over a run it can't describe.
   */
  @Transactional
  public void record(String workerId, List<RunDelta> deltas, boolean serverOnly, Instant now) {
    if (deltas == null) {
      return;
    }
    for (RunDelta d : deltas) {
      if (d.carteId().length() > 128) {
        log.warn("worker {} reported a run with a {}-character carteId; skipped", workerId, d.carteId().length());
        continue;
      }
      String name = d.name() == null || d.name().isBlank() ? unnamed(workerId, d.carteId()) : cut(d.name(), 255);
      String error = d.error() == null || d.error().isBlank() ? null : cut(d.error(), MAX_ERROR);
      RunState state = RunState.fromCarte(d.status(), error);
      Instant startedAt = plausible(d.startedAt());
      Instant endedAt = plausible(d.endedAt());
      Instant sortAt = startedAt != null ? startedAt : now;
      String trayJobId = jobId(d.trayJobId());
      // Only a code of a server run is stored: the text can quote a value. The state was read from it above.
      boolean server = serverOnly || tracker.isServerRun(workerId, d.carteId(), trayJobId);
      // CWDI-444/450: the worker's memory guard says so with a code of its own; any other code isn't taken from a worker
      String failure = state == RunState.FAILED && Why.fromMemoryGuard(d.errorCode()) ? d.errorCode() : Why.RUN_FAILED;
      String code = server && state == RunState.FAILED ? failure : null;
      repo.upsert(new RunRow(
          workerId, null, d.carteId(), trayJobId, d.kind(), name, state, cut(d.status(), 64),
          server ? null : error, code, startedAt, endedAt, now, now, sortAt));
      kept.onRun(workerId, d.carteId(), state, endedAt, now);
      tracker.onRun(workerId, trayJobId, d.carteId(), name, state, error, startedAt, endedAt, now,
          d.usage() == null ? null : d.usage().plausible(), failure); // CWDI-368, CWDI-444
    }
  }

  /** Runs reported without a name, already logged: each is logged once, not with every heartbeat. */
  private final java.util.Set<String> unnamedLogged = java.util.Collections.newSetFromMap(
      java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
          return size() > 1000;
        }
      }));

  /** A run reported without a name (CWDI-458) is called by its Carte id, and logged once. */
  private String unnamed(String workerId, String carteId) {
    if (unnamedLogged.add(workerId + "/" + carteId)) {
      log.warn("worker {} reported run {} without a name; it is called by its Carte id", workerId, carteId);
    }
    return carteId;
  }

  /**
   * The worker registered from a new process (CWDI-340). Carte holds its runs in memory, so those the old process
   * reported and didn't end are gone, and no report of their end will come. Everything active here was reported by the
   * old process: the new one sends its first heartbeat after it has registered.
   */
  @Transactional
  public void workerRestarted(String workerId, Instant startedAt, Instant now) {
    String why = "The worker restarted (its new process started at " + startedAt.truncatedTo(ChronoUnit.SECONDS)
        + ") before it reported how this run ended.";
    int n = repo.endLost(workerId, LostReason.WORKER_RESTARTED, why, now);
    if (n > 0) {
      log.warn("worker {} restarted: {} run(s) it had not ended are lost", workerId, n);
    }
    tracker.onWorkerRestarted(workerId, why, now);
  }

  /**
   * Ends the runs of workers that have been gone for {@code after} (CWDI-340). If such a worker comes back, it registers
   * again and reports all its runs, and what it says replaces this.
   */
  @Transactional
  public void loseRunsOfGoneWorkers(Duration after, Instant now) {
    int n = repo.endLostOfGoneWorkers(now.minus(after), "Tray hasn't heard from the worker for "
        + JobSupervisor.human(after) + ", so how this run ended isn't known.", now);
    if (n > 0) {
      log.warn("{} run(s) are lost: their workers have been gone for {}", n, JobSupervisor.human(after));
    }
  }

  /** Runs that hold a slot on the worker now. */
  @Transactional(readOnly = true)
  public int activeCount(String workerId) {
    return repo.countActive(workerId);
  }

  @Transactional(readOnly = true)
  public RunTotals totalsSince(Instant since) {
    return new RunTotals(repo.countSince(since), repo.countInStateSince(RunState.FAILED, since));
  }

  @Transactional(readOnly = true)
  public RunPage page(Filter filter, String cursor, int limit) {
    if (limit < 1 || limit > 500) {
      throw invalid("limit must be 1-500");
    }
    if (filter.kind() != null && !filter.kind().equals("job") && !filter.kind().equals("trans")) {
      throw invalid("kind must be job or trans");
    }
    List<RunRow> rows = repo.page(filter, decode(cursor), limit + 1);
    boolean more = rows.size() > limit;
    List<RunRow> page = more ? rows.subList(0, limit) : rows;
    String next = more ? encode(page.get(page.size() - 1)) : null;
    return new RunPage(page.stream().map(RunService::toRun).toList(), next);
  }

  @Transactional
  public int purgeUpdatedBefore(Instant cutoff) {
    return repo.deleteUpdatedBefore(cutoff);
  }

  static TrayRun toRun(RunRow r) {
    Long duration = r.startedAt() != null && r.endedAt() != null && !r.endedAt().isBefore(r.startedAt())
        ? Duration.between(r.startedAt(), r.endedAt()).toMillis()
        : null;
    return new TrayRun(r.workerId(), r.workerName(), r.carteId(), r.trayJobId(), r.kind(), r.name(), r.state(),
        r.status(), r.error(), r.errorCode(), r.startedAt(), r.endedAt(), duration);
  }

  /** The cursor is opaque to callers: base64url of "sortAt|workerId|carteId". */
  static String encode(RunRow last) {
    String raw = last.sortAt().toEpochMilli() + "|" + last.workerId() + "|" + last.carteId();
    return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
  }

  static Position decode(String cursor) {
    if (cursor == null || cursor.isBlank()) {
      return null;
    }
    try {
      String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", 3);
      return new Position(Instant.ofEpochMilli(Long.parseLong(parts[0])), parts[1], parts[2]);
    } catch (RuntimeException e) {
      throw invalid("cursor is not one this server issued");
    }
  }

  /** Before this, a time is a placeholder, not when the run ran. */
  static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");

  /**
   * Tray plugins before CWDI-189 sent Kettle's log date range as run times: 1900 for the start, and the start for the
   * end. Drop an obvious placeholder rather than sort the history by it.
   */
  static Instant plausible(Instant t) {
    return t == null || t.isBefore(EARLIEST) ? null : t;
  }

  /** A trayJobId Carte echoes back is only trusted as a job id when it is one. */
  private static String jobId(String s) {
    if (s == null || s.isBlank()) {
      return null;
    }
    try {
      String canonical = UUID.fromString(s.trim()).toString();
      return canonical.equalsIgnoreCase(s.trim()) ? canonical : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  private static ApiException invalid(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", message);
  }
}
