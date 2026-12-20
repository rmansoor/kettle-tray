package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.events.RunEventBuffer;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.runs.LostReason;
import io.github.rmansoor.tray.runs.RunState;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Moves a dispatched job as its worker reports the run (CWDI-189): {@code DISPATCHED → RUNNING → FINISHED | FAILED}.
 *
 * <p>A report only counts when it comes from the worker Tray sent the job to and, once Tray knows it, for the same
 * Carte run. So a stale run from an earlier attempt, or a run that merely copied the {@code TRAY_JOB_ID} variable,
 * can't move the job. A report that arrives before Carte's answer to the dispatch is accepted and fills in the
 * Carte id.
 *
 * <p>When a job reaches a terminal state, {@link RunEventBuffer#finalise} is called to close the event stream with a
 * synthetic {@code end} event when the worker never sent one (CWDI-209).
 */
@Component
public class JobTracker {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private final JobRepository jobs;
  private final RunEventBuffer eventBuffer;

  public JobTracker(JobRepository jobs, RunEventBuffer eventBuffer) {
    this.jobs = jobs;
    this.eventBuffer = eventBuffer;
  }

  public boolean isServerRun(String workerId, String carteId, String trayJobId) {
    return jobs.isServerRun(workerId, carteId, trayJobId);
  }

  public void onRun(String workerId, String trayJobId, String carteId, String carteName, RunState state,
      String error, Instant startedAt, Instant endedAt, Instant now) {
    if (trayJobId == null) {
      return;
    }
    Instant started = startedAt != null ? startedAt : now;
    switch (state) {
      case WAITING, RUNNING, PAUSED -> {
        if (jobs.markRunning(trayJobId, workerId, carteId, started)) {
          jobs.setCarteName(trayJobId, carteName);
          audit.info("job {} running on {} ({})", trayJobId, workerId, carteId);
        }
      }
      case FINISHED, FAILED, STOPPED -> {
        JobState to = state == RunState.FINISHED ? JobState.FINISHED : JobState.FAILED;
        String why = state == RunState.STOPPED
            ? "stopped on the worker"
            : state == RunState.FAILED ? (error == null ? "the run failed on the worker" : error) : null;
        Why reason = why == null ? Why.NONE
            : Why.of(state == RunState.STOPPED ? Why.RUN_STOPPED : Why.RUN_FAILED, why);
        Instant ended = endedAt != null ? endedAt : now;
        if (jobs.markEnded(trayJobId, workerId, carteId, to, started, ended, reason)) {
          jobs.recordAttempt(trayJobId, to.name(), true, ended, reason);
          audit.info("job {} {} on {} ({})", trayJobId, to, workerId, carteId);
          // Ends the run's event stream if the worker's own end event hasn't (CWDI-209). Only for a report that
          // moved the job: a stale attempt's run must not end the current one's stream. Tray may hear the end in a
          // heartbeat before the worker's last batch arrives; that batch is then dropped, and the stream still ends
          // with the run's state.
          eventBuffer.finalise(trayJobId, state.wire(), why);
        }
      }
      case LOST -> { } // a worker doesn't report this; see onWorkerRestarted
    }
  }

  /**
   * The worker restarted (CWDI-340): the jobs it was running are lost, or back in the queue if they have attempts left
   * ({@code maxAttempts}), as when a worker goes offline. A job that is only DISPATCHED stays as it is, because the new
   * process may have received it; if nobody reports its run, the ack timeout ends it. Runs in the registration's
   * transaction, with the jobs locked, so nobody can move one between the two changes below.
   */
  public void onWorkerRestarted(String workerId, String why, Instant now) {
    LostReason reason = LostReason.WORKER_RESTARTED;
    for (JobRow job : jobs.findRunningForUpdate(workerId)) {
      boolean retry = job.attempts() < job.maxAttempts();
      String error = "attempt " + job.attempts() + " of " + job.maxAttempts() + " lost: " + why;
      jobs.recordAttempt(job.jobId(), "LOST", true, now, Why.lost(reason, why));
      if (retry) {
        jobs.requeueLost(job.jobId(), JobState.RUNNING, workerId, Why.lost(reason, error));
        eventBuffer.requeued(job.jobId(), why, reason.wire());
      } else {
        jobs.endActive(job.jobId(), JobState.RUNNING, workerId, JobState.LOST, now, Why.lost(reason, error));
        eventBuffer.finalise(job.jobId(), "lost", why, reason.wire());
      }
      audit.info("job {} {}: worker {} restarted", job.jobId(), retry ? "re-queued" : "LOST", workerId);
    }
  }
}
