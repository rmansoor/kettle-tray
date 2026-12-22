package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.api.Dtos.JobList;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.api.Dtos.PlacementPreview;
import io.github.rmansoor.tray.jobs.JobService;
import io.github.rmansoor.tray.jobs.JobState;
import io.github.rmansoor.tray.jobs.ServerRuns;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.security.TrayRoles;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The job queue (CWDI-187): submit with the submit token or the admin token; listing is admin-only. */
@RestController
@RequestMapping("/api/v1/jobs")
class JobController {

  private final JobService jobs;
  private final PrivateLink link;

  JobController(JobService jobs, PrivateLink link) {
    this.link = link;
    this.jobs = jobs;
  }

  @PostMapping
  ResponseEntity<Job> submit(@Valid @RequestBody JobSubmission submission, Authentication auth,
      HttpServletRequest request) {
    if (ServerRuns.SOURCE.equals(submission.source().type()) && !link.of(request)) {
      throw new ApiException(HttpStatus.CONFLICT, "link_not_secure",
          "The Pentaho Server must send its runs to Tray over https.");
    }
    JobService.Submitted s = jobs.submit(submission, caller(auth));
    Job job = s.job();
    return !s.created() ? ResponseEntity.ok(job) : ResponseEntity.created(URI.create("/api/v1/jobs/" + job.jobId())).body(job);
  }

  @GetMapping
  JobList list(@RequestParam(required = false) List<JobState> state, @RequestParam(defaultValue = "100") int limit) {
    return new JobList(jobs.list(state, limit));
  }

  /** For submitters only: a run id is unique per submitter, so for an admin it could mean two jobs. */
  @GetMapping("/by-run/{runId}")
  ResponseEntity<Job> byRun(@PathVariable String runId, Authentication auth, HttpServletRequest request) {
    if (!link.of(request)) { // the answer has the keys the server seals the run with
      throw new ApiException(HttpStatus.CONFLICT, "link_not_secure",
          "The Pentaho Server must ask Tray for its runs over https.");
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.getByRunId(runId, auth.getName()));
  }

  @GetMapping("/{jobId}")
  Job get(@PathVariable String jobId, Authentication auth) {
    own(jobId, auth);
    return jobs.get(jobId);
  }

  /** Admin only (falls under /api/v1/** in SecurityConfig). */
  @GetMapping("/{jobId}/placement")
  PlacementPreview placement(@PathVariable String jobId) {
    return jobs.previewPlacement(jobId);
  }

  @GetMapping("/{jobId}/attempts")
  Dtos.JobAttempts attempts(@PathVariable String jobId, Authentication auth) {
    own(jobId, auth);
    return new Dtos.JobAttempts(jobs.attempts(jobId));
  }

  @PostMapping("/{jobId}/cancel")
  Job cancel(@PathVariable String jobId, Authentication auth) {
    own(jobId, auth);
    return jobs.cancel(jobId, caller(auth));
  }

  private void own(String jobId, Authentication auth) {
    if (!TrayRoles.isAdmin(auth)) {
      jobs.requireOwn(jobId, auth.getName());
    }
  }

  /**
   * Who queued or cancelled a job: {@code admin}, {@code submitter} (the default submit token), or the name of a named
   * submit token (CWDI-209). A job's submitter is the only non-admin who may read or cancel it.
   */
  static String caller(Authentication auth) {
    return TrayRoles.isAdmin(auth) ? "admin" : auth.getName();
  }
}
