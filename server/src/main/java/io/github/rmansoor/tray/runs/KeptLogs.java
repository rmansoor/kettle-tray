package io.github.rmansoor.tray.runs;

import io.github.rmansoor.tray.api.Dtos.KeptLog;
import io.github.rmansoor.tray.api.Dtos.RunDetails;
import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.api.Dtos.RunPart;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.runs.KeptLogRepository.Row;
import io.github.rmansoor.tray.runs.KeptLogRepository.State;
import io.github.rmansoor.tray.runs.LogVault.Sealed;
import io.github.rmansoor.tray.runs.RunRepository.RunRow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The logs, diagrams and final figures of ended runs (CWDI-250): which are wanted, what is kept, and for how long. When
 * a heartbeat says that a run ended, its log is wanted in that same transaction, so none is forgotten when Tray stops
 * right after. {@link io.github.rmansoor.tray.jobs.LogFetcher} gets it.
 */
@Service
public class KeptLogs {

  private static final Logger log = LoggerFactory.getLogger(KeptLogs.class);
  /** Text in one answer, in characters. */
  static final int PAGE = 1_000_000;
  /** Tries go on this long after a run ended. */
  static final Duration GIVE_UP_AFTER = Duration.ofHours(24);
  private static final Duration FIRST_PAUSE = Duration.ofSeconds(15);
  private static final Duration LONGEST_PAUSE = Duration.ofHours(1);
  /** A fetch takes at most a few minutes; after this, another may start. Also what makes a restart of Tray harmless. */
  private static final Duration CLAIM = Duration.ofMinutes(15);
  private static final int MAX_FIGURES = 4 * 1024 * 1024;
  private static final String LOG = "log";
  private static final String DETAILS = "details";

  /** A log to fetch. */
  public record Wanted(String workerId, String carteId, Object row) {}

  /** What was found out about one part of a run: the run itself, or what one of a job's entries ran. */
  public record KeptPart(List<RunPart> path, RunDetails details) {}

  private record KeptParts(List<KeptPart> parts) {}

  private final KeptLogRepository repo;
  private final RunRepository runs;
  private final LogVault vault;
  private final RunLogProperties props;
  private final Duration retention;
  private final JsonMapper json;
  private final Clock clock;

  KeptLogs(KeptLogRepository repo, RunRepository runs, LogVault vault, RunLogProperties props, TrayProperties tray,
      JsonMapper json, Clock clock) {
    this.repo = repo;
    this.runs = runs;
    this.vault = vault;
    this.props = props;
    this.retention = props.retention(tray.runs().retention());
    this.json = json;
    this.clock = clock;
  }

  /** Called for every run a heartbeat reports, in its transaction. Reporting the same end again changes nothing. */
  public void onRun(String workerId, String carteId, RunState state, Instant endedAt, Instant now) {
    if (!state.isFinal()) {
      if (state == RunState.RUNNING || state == RunState.PAUSED) {
        repo.delete(workerId, carteId); // started again under the same id: what is kept is about another execution
      }
      return;
    }
    Optional<Row> known = repo.find(workerId, carteId);
    if (known.isPresent()) {
      Instant before = known.get().reportedEnd();
      if (before == null || endedAt == null || before.toEpochMilli() == endedAt.toEpochMilli()) {
        return;
      }
      repo.delete(workerId, carteId);
    }
    Instant keepFrom = endedAt != null && endedAt.isBefore(now) ? endedAt : now;
    if (vault.problem() == null && keepFrom.isAfter(now.minus(retention))) {
      repo.want(workerId, carteId, endedAt, keepFrom, now);
    }
  }

  // ---- for the fetcher ----

  @Transactional
  public Optional<Wanted> claimNext() {
    if (vault.problem() != null) {
      return Optional.empty();
    }
    Instant now = clock.instant();
    return repo.nextDue(now).filter(r -> repo.claim(r, now.plus(CLAIM)))
        .map(r -> new Wanted(r.workerId(), r.carteId(), r));
  }

  /**
   * The worker is still streaming the run's log (CWDI-651): asks again after {@code pause}, without counting a try, as
   * long as the run ended less than {@code longest} ago.
   *
   * @return false when it waited long enough: fetch now
   */
  @Transactional
  public boolean waitForStream(Wanted w, Duration pause, Duration longest) {
    Row r = (Row) w.row();
    Instant now = clock.instant();
    if (!now.isBefore(r.wantedAt().plus(longest))) {
      return false;
    }
    repo.later(r, now.plus(pause), "log_streaming");
    return true;
  }

  /** @param last asking again can't help */
  @Transactional
  public void failed(Wanted w, String reason, boolean last) {
    Row r = (Row) w.row();
    Instant now = clock.instant();
    if (last || !now.isBefore(r.wantedAt().plus(GIVE_UP_AFTER))) {
      repo.giveUp(r, reason);
      log.info("the log of run {} on worker {} isn't available: {}", oneLine(r.carteId()), r.workerId(), reason);
      return;
    }
    Duration pause = FIRST_PAUSE.multipliedBy(1L << Math.min(r.tries(), 20));
    repo.retry(r, now.plus(pause.compareTo(LONGEST_PAUSE) < 0 ? pause : LONGEST_PAUSE), reason);
  }

  @Transactional
  public void keep(Wanted w, String text, List<KeptPart> parts, boolean shortened, boolean truncated) {
    Row r = (Row) w.row();
    Instant now = clock.instant();
    if (expired(r, now)) {
      return; // the clean-up says so in the row
    }
    Sealed sealed = vault.seal(LOG, r.workerId(), r.carteId(), text.getBytes(StandardCharsets.UTF_8));
    byte[] figures = figures(parts);
    byte[] details = figures == null ? null : vault.seal(DETAILS, r.workerId(), r.carteId(), figures).data();
    if (repo.keep(r, now, sealed.keyId(), sealed.data(), details, shortened, truncated)) {
      makeRoom();
    }
  }

  /** As many parts as fit, the run itself first; null for none. */
  private byte[] figures(List<KeptPart> parts) {
    for (int n = parts.size(); n > 0; n /= 2) {
      byte[] b = json.writeValueAsBytes(new KeptParts(parts.subList(0, n)));
      if (b.length <= MAX_FIGURES) {
        return b;
      }
    }
    return null;
  }

  public int maxBytes() {
    return (int) props.maxSize().toBytes();
  }

  // ---- for the page ----

  /** Whether a run's log is kept, and if not, why. Holds nothing of the log. */
  @Transactional(readOnly = true)
  public KeptLog status(String workerId, String carteId) {
    RunRow run = runs.find(workerId, carteId).orElseThrow(KeptLogs::unknownRun);
    Row r = repo.find(workerId, carteId).orElse(null);
    int days = (int) retention.toDays();
    String off = vault.problem() == null ? null : vault.problem().name().toLowerCase(java.util.Locale.ROOT);
    if (r == null && run.state() == RunState.LOST) {
      return new KeptLog("unavailable", "run_gone", null, null, false, false, false, days); // it was in the old process
    }
    if (r == null) {
      boolean old = run.state().isFinal() && run.endedAt() != null && !run.endedAt().isAfter(clock.instant().minus(retention));
      return new KeptLog(old ? "expired" : off != null ? "off" : "none", old ? null : off, null, null, false, false, false, days);
    }
    if (r.state() == State.KEPT || r.state() == State.WANTED) {
      if (expired(r, clock.instant())) {
        return new KeptLog("expired", null, null, null, false, false, false, days);
      }
      if (r.state() == State.WANTED) {
        return new KeptLog(off != null ? "off" : "wanted", off != null ? off : r.reason(), null, null, false, false, false, days);
      }
      boolean open = vault.has(r.keyId());
      return new KeptLog(open ? "kept" : "locked", open ? null : "key " + r.keyId(), r.keptAt(),
          r.keepFrom().plus(retention), r.shortened(), r.truncated(), open && r.hasDetails(), days);
    }
    return new KeptLog(r.state().name().toLowerCase(java.util.Locale.ROOT), r.reason(), null, null, false, false, false, days);
  }

  /**
   * Part of a kept log, from its start.
   *
   * @param from the previous answer's {@code nextLine}: here, a place in the text
   */
  @Transactional(readOnly = true)
  public RunLog read(String workerId, String carteId, int from) {
    Row r = readable(workerId, carteId);
    String text = new String(open(r, LOG, false), StandardCharsets.UTF_8);
    int start = Math.min(from, text.length());
    int end = Math.min(text.length(), start + PAGE);
    if (end < text.length()) {
      int line = text.lastIndexOf('\n', end - 1);
      end = line >= start ? line + 1 : Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end;
    }
    return new RunLog(text.substring(start, end), end, r.truncated(), end < text.length(), false);
  }

  /** A run's final figures and diagram, or those of what an entry ran. */
  @Transactional(readOnly = true)
  public RunDetails details(String workerId, String carteId, List<RunPart> path) {
    Row r = readable(workerId, carteId);
    if (r.hasDetails()) {
      for (KeptPart p : json.readValue(open(r, DETAILS, true), KeptParts.class).parts()) {
        if (p.path().equals(path)) {
          return p.details();
        }
      }
    }
    throw new ApiException(HttpStatus.NOT_FOUND, path.isEmpty() ? "not_kept" : "no_such_sub_run",
        "Tray keeps no details of this " + (path.isEmpty() ? "run." : "entry."));
  }

  private Row readable(String workerId, String carteId) {
    Row r = repo.find(workerId, carteId).orElse(null);
    if (r == null || r.state() != State.KEPT || expired(r, clock.instant())) {
      throw new ApiException(HttpStatus.NOT_FOUND, "not_kept", "Tray keeps no log of this run.");
    }
    return r;
  }

  private byte[] open(Row r, String purpose, boolean details) {
    try {
      return vault.open(r.keyId(), purpose, r.workerId(), r.carteId(), repo.data(r, details));
    } catch (LogVault.CantOpen e) {
      log.error("the kept {} of run {} on worker {} can't be read: {}", purpose, oneLine(r.carteId()), r.workerId(), e.getMessage());
      throw new ApiException(HttpStatus.CONFLICT, "kept_log_locked", "The kept log can't be decrypted with the keys Tray has.");
    }
  }

  // ---- deleting ----

  /** At the start too: logs whose time ran out while Tray was off are really deleted, not just hidden. */
  @EventListener(ApplicationReadyEvent.class)
  @Scheduled(fixedDelayString = "${tray.runs.logs.clean-interval:1h}", initialDelayString = "${tray.runs.logs.clean-interval:1h}")
  @Transactional
  public void cleanUp() {
    int n = repo.expire(clock.instant().minus(retention));
    if (n > 0) {
      log.info("deleted {} kept run log(s) older than {} days", n, retention.toDays());
    }
    makeRoom();
  }

  private void makeRoom() {
    int n = 0;
    while (repo.totalSize() > props.totalSize().toBytes() && repo.dropOldest()) {
      n++;
    }
    if (n > 0) {
      log.warn("deleted the {} oldest kept run log(s) early: together they were over tray.runs.logs.total-size ({})", n, props.totalSize());
    }
  }

  private boolean expired(Row r, Instant now) {
    return !r.keepFrom().isAfter(now.minus(retention));
  }

  private static ApiException unknownRun() {
    return new ApiException(HttpStatus.NOT_FOUND, "unknown_run", "Tray knows no such run on this worker.");
  }

  /** A worker chose the id; keep it on one line. */
  private static String oneLine(String s) {
    return s.replaceAll("\\p{Cntrl}", "?");
  }
}
