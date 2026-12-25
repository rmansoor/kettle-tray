package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunUsage;
import io.github.rmansoor.tray.events.RunEventBuffer;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.registry.WorkerRest;
import io.github.rmansoor.tray.runs.LostReason;
import io.github.rmansoor.tray.runs.RunState;
import java.time.Instant;
import java.util.List;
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
  private final PipelineHistory history;
  private final WorkerRest rest;
  private final StrayRuns strays;

  public JobTracker(JobRepository jobs, RunEventBuffer eventBuffer, PipelineHistory history, WorkerRest rest,
      StrayRuns strays) {
    this.rest = rest;
    this.strays = strays;
    this.jobs = jobs;
    this.eventBuffer = eventBuffer;
    this.history = history;
  }

  public boolean isServerRun(String workerId, String carteId, String trayJobId) {
    return jobs.isServerRun(workerId, carteId, trayJobId);
  }

  public void onRun(String workerId, String trayJobId, String carteId, String carteName, RunState state,
      String error, Instant startedAt, Instant endedAt, Instant now) {
    onRun(workerId, trayJobId, carteId, carteName, state, error, startedAt, endedAt, now, null);
  }

  /** As above, with what the run used when the worker measured it (CWDI-368). */
  public void onRun(String workerId, String trayJobId, String carteId, String carteName, RunState state,
      String error, Instant startedAt, Instant endedAt, Instant now, RunUsage usage) {
    onRun(workerId, trayJobId, carteId, carteName, state, error, startedAt, endedAt, now, usage, Why.RUN_FAILED);
  }

  /** @param failure the code of a failure: {@link Why#RUN_FAILED}, or {@link Why#MEMORY_GUARD} (CWDI-444) or {@link Why#MEMORY_SHARE} (CWDI-450) */
  public void onRun(String workerId, String trayJobId, String carteId, String carteName, RunState state,
      String error, Instant startedAt, Instant endedAt, Instant now, RunUsage usage, String failure) {
    if (trayJobId == null) {
      return;
    }
    Instant started = startedAt != null ? startedAt : now;
    switch (state) {
      case WAITING, RUNNING, PAUSED -> {
        if (jobs.markRunning(trayJobId, workerId, carteId, started)
            || returned(trayJobId, workerId, carteId, carteName, state, endedAt, now)
            && jobs.markRunning(trayJobId, workerId, carteId, started)) {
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
            : state == RunState.FAILED && Why.fromMemoryGuard(failure) ? Why.forEveryJob(failure, why)
            : Why.of(state == RunState.STOPPED ? Why.RUN_STOPPED : Why.RUN_FAILED, why);
        Instant ended = endedAt != null ? endedAt : now;
        if (jobs.markEnded(trayJobId, workerId, carteId, to, started, ended, reason)
            || returned(trayJobId, workerId, carteId, carteName, state, ended, now)
            && jobs.markEnded(trayJobId, workerId, carteId, to, started, ended, reason)) {
          jobs.recordAttempt(trayJobId, to.name(), true, ended, reason);
          history.ended(trayJobId, to.name(), usage); // what the next run of this pipeline can expect (CWDI-333)
          if (to == JobState.FINISHED) {
            rest.succeeded(workerId); // a run that ends well ends the worker's failure count (CWDI-335)
          }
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
   * A report the job didn't take: is it the run of an attempt Tray recorded as lost, from a worker that came back
   * (CWDI-434)? Then the run went on while Tray couldn't hear from the worker:
   * <ul>
   *   <li>the job is still queued, not sent again: it is that attempt again, and the report moves it (true);</li>
   *   <li>the job was sent again and the run is still going: Tray asks the worker to stop it, so the pipeline doesn't
   *       run twice to the end;</li>
   *   <li>the job was sent again and the run had already ended: the lost attempt's record says so, as the pipeline
   *       may have run twice.</li>
   * </ul>
   */
  private boolean returned(String jobId, String workerId, String carteId, String carteName, RunState state,
      Instant endedAt, Instant now) {
    JobRepository.LostAttempt lost = jobs.findLostAttempt(jobId, workerId, carteId).orElse(null);
    if (lost == null) {
      return false;
    }
    JobRepository.JobRow job = jobs.find(jobId).orElse(null);
    if (job == null) {
      return false;
    }
    if (job.state() == JobState.QUEUED && jobs.resumeLostAttempt(jobId, workerId, carteId, lost)) {
      jobs.noteLostAttempt(lost.id(), "; the worker came back with this run still going, so Tray followed it again",
          true);
      audit.info("job {}: worker {} came back with attempt {} ({}); following it again", jobId, workerId,
          lost.attempt(), carteId);
      return true;
    }
    if (state.isFinal()) {
      jobs.noteLostAttempt(lost.id(), "; the worker came back: this run had ended " + state.name() + " at "
          + endedAt + ", so the pipeline may have run twice", false);
      audit.warn("job {}: attempt {} on {} ({}) ended {} after Tray had sent the job again; it may have run twice",
          jobId, lost.attempt(), workerId, carteId, state);
    } else {
      strays.add(new StrayRuns.Stray(jobId, workerId, job.kind(), carteName, carteId));
      jobs.noteLostAttempt(lost.id(), "; the worker came back with this run still going after the job was sent again, "
          + "so Tray stopped it", false);
      audit.warn("job {}: worker {} came back with attempt {} ({}) still going after the job was sent again; stopping it",
          jobId, workerId, lost.attempt(), carteId);
    }
    return false;
  }

  /**
   * The worker restarted (CWDI-340): the jobs it was running are lost, or back in the queue if they have attempts left
   * ({@code maxAttempts}), as when a worker goes offline. A job that is only DISPATCHED stays as it is, because the new
   * process may have received it; if nobody reports its run, the ack timeout ends it. Runs in the registration's
   * transaction, with the jobs locked, so nobody can move one between the two changes below.
   */
  public void onWorkerRestarted(String workerId, String why, Instant now) {
    LostReason reason = LostReason.WORKER_RESTARTED;
    List<JobRow> running = jobs.findRunningForUpdate(workerId);
    if (!running.isEmpty()) {
      rest.failed(workerId, reason.wire(), why); // one restart is one failure, however many runs it lost (CWDI-335)
    }
    for (JobRow job : running) {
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
