package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.api.Dtos.JobLog;
import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.jobs.JobService;
import io.github.rmansoor.tray.jobs.JobState;
import io.github.rmansoor.tray.jobs.RunLogClient;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.runs.KeptLogs;
import io.github.rmansoor.tray.security.TrayRoles;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The log of a job's run, for administrators, and for a submitter of its own runs of the Pentaho Server: from the worker while it has the run, then the one Tray keeps,
 * if it keeps any. Never cached, and never sent without an audit line. A log that isn't there yet and one that is gone
 * for good have different codes, so the Pentaho Server knows whether to ask again.
 */
@RestController
class JobLogController {

  private static final Logger AUDIT = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  static final String WORKER = "worker";
  static final String KEPT = "kept";
  private static final Set<JobState> ACTIVE = Set.of(JobState.QUEUED, JobState.DISPATCHED, JobState.RUNNING);

  private final JobService jobs;
  private final RunLogClient worker;
  private final KeptLogs kept;
  private final PrivateLink link;
  private final int heartbeatSeconds;
  private final BooleanSupplier auditOn;
  private final Consumer<String> audit;

  @Autowired
  JobLogController(JobService jobs, RunLogClient worker, KeptLogs kept, TrayProperties props, PrivateLink link) {
    this(jobs, worker, kept, link, props.heartbeatSeconds(), AUDIT::isInfoEnabled, AUDIT::info);
  }

  JobLogController(JobService jobs, RunLogClient worker, KeptLogs kept, PrivateLink link, int heartbeatSeconds,
      BooleanSupplier auditOn,
      Consumer<String> audit) {
    this.jobs = jobs;
    this.worker = worker;
    this.kept = kept;
    this.link = link;
    this.heartbeatSeconds = heartbeatSeconds;
    this.auditOn = auditOn;
    this.audit = audit;
  }

  /**
   * @param source the previous answer's, with its {@code next} as {@code from}. The two logs count differently, so when
   *     the answer comes from the other one it starts anew, and the reader replaces what it has
   */
  @GetMapping("/api/v1/jobs/{jobId}/log")
  ResponseEntity<JobLog> log(@PathVariable String jobId, @RequestParam(defaultValue = "0") int from,
      @RequestParam(required = false) String source, Authentication caller, HttpServletRequest request) {
    if (!TrayRoles.isAdmin(caller)) {
      if (!link.of(request)) { // before anything is looked up
        throw new ApiException(HttpStatus.CONFLICT, "link_not_secure", "Tray sends a log to a submitter only over https.");
      }
      jobs.requireOwnServerRun(jobId, caller.getName());
    }
    if (from < 0 || source != null && !source.equals(WORKER) && !source.equals(KEPT) || from > 0 && source == null) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
          "from must be at least 0 and needs a source, worker or kept: send both as the previous answer had them");
    }
    Job job = jobs.get(jobId);
    if (!auditOn.getAsBoolean()) {
      throw new ApiException(HttpStatus.CONFLICT, "audit_off", "Tray's audit log is turned off, so it shows no logs. "
          + "Set logging.level.io.github.rmansoor.tray.audit to INFO.");
    }
    audit.accept("job log read job=" + job.jobId() + " source=" + source + " from=" + from + " actor=" + caller.getName());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(read(job, from, source));
  }

  private JobLog read(Job job, int from, String source) {
    boolean active = ACTIVE.contains(job.state());
    if (job.workerId() == null || job.carteId() == null) {
      throw active ? notYet("The run hasn't started yet.") : gone("The job ended without a run.");
    }
    if (KEPT.equals(source)) {
      return kept(job, from);
    }
    ApiException problem;
    try {
      return answer(WORKER, worker.read(job.workerId(), job.carteId(), from));
    } catch (ApiException e) {
      problem = e;
    }
    if (active) {
      throw problem.status() == HttpStatus.NOT_FOUND ? notYet("The worker hasn't reported the run yet.") : problem;
    }
    try {
      return kept(job, 0);
    } catch (ApiException e) {
      // A worker that may answer again still has the log, so that is the better reason, unless the run is lost.
      throw e.code().equals("log_gone") && problem.status() != HttpStatus.NOT_FOUND && job.state() != JobState.LOST
          ? problem : e;
    }
  }

  private JobLog kept(Job job, int from) {
    try {
      return answer(KEPT, kept.read(job.workerId(), job.carteId(), from));
    } catch (ApiException e) {
      if (!e.code().equals("not_kept")) {
        throw e;
      }
    }
    String state;
    try {
      state = kept.status(job.workerId(), job.carteId()).state();
    } catch (ApiException e) {
      state = "none"; // Tray no longer knows the run
    }
    throw state.equals("wanted") ? notYet("Tray is still fetching the run's log.")
        : gone("The run's log is gone: the worker doesn't have it any more, and Tray keeps none.");
  }

  private static JobLog answer(String source, RunLog l) {
    return new JobLog(source, l.text(), l.nextLine(), l.truncated(), l.more(), l.running());
  }

  private ApiException notYet(String message) {
    return new ApiException(HttpStatus.CONFLICT, "log_not_yet", message, heartbeatSeconds);
  }

  private static ApiException gone(String message) {
    return new ApiException(HttpStatus.NOT_FOUND, "log_gone", message);
  }
}
