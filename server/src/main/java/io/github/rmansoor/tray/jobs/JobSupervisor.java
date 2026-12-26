package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.events.RunEventBuffer;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.registry.OutOfMemoryAttribution;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRest;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import io.github.rmansoor.tray.runs.LostReason;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Watches jobs that workers hold (CWDI-190), each dispatch pass:
 * <ul>
 *   <li>its worker went OFFLINE or deregistered: the job is LOST, or back in the queue if it has attempts left;</li>
 *   <li>still DISPATCHED after {@code tray.dispatch.ack-timeout} without its worker reporting the run: lost too;</li>
 *   <li>past its {@code timeoutSeconds}: Tray asks Carte to stop the run and the job FAILS (timeout).</li>
 * </ul>
 * A queued job that waits because no worker has the plugins it needs (CWDI-365) FAILS once its {@code timeoutSeconds}
 * have passed since it was submitted: no worker would have run it. Other queued jobs wait as long as their caller lets
 * them.
 * A STALE worker is not lost yet: it usually comes back with its runs still going, and running the job again
 * elsewhere meanwhile would run it twice. Its lease ending (OFFLINE) is the point where Tray gives up on it.
 */
@Component
public class JobSupervisor {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private final JobRepository jobs;
  private final WorkerRepository workers;
  private final CarteClient carte;
  private final TrayProperties props;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final RunEventBuffer eventBuffer;

  private final WorkerRest rest;
  private final StrayRuns strays;
  /**
   * When this Tray started (CWDI-433): a job sent before an outage is waited for at least the ack timeout past the
   * start, as its worker couldn't report the run while Tray was down.
   */
  private final Instant startedAt;
  private OutOfMemoryAttribution oom;

  /** CWDI-451: tells a run lost to the worker running out of memory from one it simply didn't report. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setOutOfMemoryAttribution(OutOfMemoryAttribution oom) {
    this.oom = oom;
  }

  public JobSupervisor(JobRepository jobs, WorkerRepository workers, CarteClient carte, TrayProperties props,
      Clock clock, TransactionTemplate tx, RunEventBuffer eventBuffer, WorkerRest rest, StrayRuns strays) {
    this.rest = rest;
    this.strays = strays;
    this.eventBuffer = eventBuffer;
    this.jobs = jobs;
    this.workers = workers;
    this.carte = carte;
    this.props = props;
    this.clock = clock;
    this.tx = tx;
    this.startedAt = clock.instant();
  }

  /** One pass; returns how many jobs it lost, re-queued or timed out. */
  public int superviseOnce() {
    int changed = 0;
    for (JobRow job : jobs.findActive()) {
      Instant now = clock.instant();
      Optional<WorkerRow> worker = workers.find(job.workerId());
      WorkerState ws = worker.map(WorkerRow::state).orElse(WorkerState.DEREGISTERED);
      if (ws == WorkerState.OFFLINE || ws == WorkerState.DEREGISTERED) {
        changed += lose(job, "worker " + job.workerId() + " went " + ws + " while it held the job",
            LostReason.WORKER_GONE, now) ? 1 : 0;
      } else if (job.state() == JobState.DISPATCHED && job.dispatchedAt() != null
          && !later(job.dispatchedAt(), startedAt).plus(props.dispatch().ackTimeout()).isAfter(now)) {
        // CWDI-451: the worker ran out of memory before it reported the run, and came back without it
        changed += (oom != null && oom.ranOutOfMemoryAfter(job.workerId(), job.dispatchedAt())
            ? lose(job, OutOfMemoryAttribution.WORDS, LostReason.WORKER_OUT_OF_MEMORY, now)
            : lose(job, "worker " + job.workerId() + " didn't report the run within "
                + human(props.dispatch().ackTimeout()), LostReason.NOT_REPORTED, now)) ? 1 : 0;
      } else if (timedOut(job, now) && !worker.map(carte::mustWaitFor).orElse(false)) { // or the run would go on
        changed += timeOut(job, worker.orElse(null), now) ? 1 : 0;
      }
    }
    for (JobRow job : jobs.findWaitingForPlugins()) {
      changed += noPlugins(job, clock.instant()) ? 1 : 0;
    }
    stopStrays();
    return changed;
  }

  /** Asks returning workers to stop the runs of attempts Tray gave up on and sent again (CWDI-434). Best effort. */
  void stopStrays() {
    for (StrayRuns.Stray s : strays.drain()) {
      String problem = workers.find(s.workerId())
          .map(w -> carte.stop(w.workerId(), w.advertisedUrl(), s.kind(), s.carteName(), s.carteId()))
          .orElse("the worker is gone");
      if (problem == null) {
        audit.info("job {}: stopped the run {} on {} that Tray had given up on", s.jobId(), s.carteId(), s.workerId());
      } else {
        audit.warn("job {}: couldn't stop the run {} on {} that Tray had given up on: {}", s.jobId(), s.carteId(),
            s.workerId(), problem);
      }
    }
  }

  /** CWDI-365: FAILED once its time limit has passed since it was submitted, still without a worker that has the plugins. */
  boolean noPlugins(JobRow job, Instant now) {
    if (job.submittedAt().plusSeconds(job.timeoutSeconds()).isAfter(now)) {
      return false;
    }
    String missing = job.missingPluginsJson() == null ? "" : ": " + job.missingPluginsJson().replaceAll("[\\[\\]\"]", "")
        .replace(",", ", ");
    String error = "no worker had the plugins it needs within " + human(Duration.ofSeconds(job.timeoutSeconds())) + missing;
    Why why = Why.of(Why.MISSING_PLUGINS, error);
    if (!jobs.compareAndSetState(job.jobId(), JobState.QUEUED, JobState.FAILED, now, why)) {
      return false; // dispatched or cancelled meanwhile
    }
    audit.info("job {} failed: {}", job.jobId(), job.server() != null ? Why.MISSING_PLUGINS : error);
    eventBuffer.finalise(job.jobId(), "failed", error);
    return true;
  }

  private static Instant later(Instant a, Instant b) {
    return a.isAfter(b) ? a : b;
  }

  static boolean timedOut(JobRow job, Instant now) {
    if (job.timeoutSeconds() == null) {
      return false;
    }
    Instant from = job.startedAt() != null ? job.startedAt() : job.dispatchedAt();
    return from != null && !from.plusSeconds(job.timeoutSeconds()).isAfter(now);
  }

  /** Lost: back in the queue if attempts are left (maxAttempts), else LOST for good. */
  boolean lose(JobRow job, String why, LostReason reason, Instant now) {
    boolean retry = job.attempts() < job.maxAttempts();
    Boolean done = tx.execute(status -> {
      String error = "attempt " + job.attempts() + " of " + job.maxAttempts() + " lost: " + why;
      jobs.recordAttempt(job.jobId(), "LOST", true, now, Why.lost(reason, why));
      boolean ok = retry
          ? jobs.requeueLost(job.jobId(), job.state(), job.workerId(), Why.lost(reason, error))
          : jobs.endActive(job.jobId(), job.state(), job.workerId(), JobState.LOST, now, Why.lost(reason, error));
      if (!ok) {
        status.setRollbackOnly(); // the worker reported the run meanwhile: nothing was lost
      }
      return ok;
    });
    if (Boolean.TRUE.equals(done)) {
      audit.info("job {} {}: {}", job.jobId(), retry ? "re-queued" : "LOST", why);
      // The worker lost the run (CWDI-335); runs lost together in one incident count once.
      rest.failed(job.workerId(), reason.wire(), why);
      // CWDI-209: a lost run's stream ends as lost; a re-queued one stays open for the next attempt.
      if (retry) {
        eventBuffer.requeued(job.jobId(), why, reason.wire());
      } else {
        eventBuffer.finalise(job.jobId(), "lost", why, reason.wire());
      }
      return true;
    }
    return false;
  }

  /** Stop the run on Carte (best effort), then FAILED. A timeout isn't retried: the job would likely time out again. */
  boolean timeOut(JobRow job, WorkerRow worker, Instant now) {
    String why = "timed out after " + human(Duration.ofSeconds(job.timeoutSeconds()));
    String stopProblem = worker == null ? "the worker is gone"
        : carte.stop(worker.workerId(), worker.advertisedUrl(), job.kind(), jobs.findCarteName(job.jobId()), job.carteId());
    String error = stopProblem == null ? why + "; Carte stopped the run" : why + "; " + stopProblem;
    Boolean done = tx.execute(status -> {
      boolean ok = jobs.endActive(job.jobId(), job.state(), job.workerId(), JobState.FAILED, now, Why.of(Why.TIMED_OUT, error));
      if (ok) {
        jobs.recordAttempt(job.jobId(), "TIMED_OUT", true, now, Why.of(Why.TIMED_OUT, error));
      }
      return ok;
    });
    if (Boolean.TRUE.equals(done)) {
      audit.info("job {} failed: {}", job.jobId(), error);
      eventBuffer.finalise(job.jobId(), "failed", error);
      return true;
    }
    return false;
  }

  /** "2m", "90s", "1h30m". */
  public static String human(Duration d) {
    long s = d.toSeconds();
    if (s % 60 != 0 || s < 60) {
      return s + "s";
    }
    long m = s / 60;
    return m % 60 == 0 ? (m / 60) + "h" : m >= 60 ? (m / 60) + "h" + (m % 60) + "m" : m + "m";
  }
}
