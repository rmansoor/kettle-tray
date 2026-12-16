package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunControl;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.WorkerRunCall.Question;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.runs.RunRepository;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Stops, pauses or resumes a run through its worker's {@code POST /kettle/trayControl/} (CWDI-247). See
 * {@link WorkerRunCall}.
 *
 * <p>The answer is what the worker says, never what was hoped for: a run that ended by itself a moment ago is
 * {@code finished}, not stopped, and one that still finishes its current work is {@code stopping}.
 */
@Component
public class RunControlClient {

  private static final Question CONTROL = new Question("controls", "run_control", RegistryService.RUN_CONTROL,
      "/kettle/trayControl/", "CWDI-247", 16 * 1024, true);
  private static final Set<String> STATES =
      Set.of("waiting", "running", "paused", "stopping", "finished", "failed", "stopped");

  private final WorkerRunCall worker;
  private final RunRepository runs;
  private final JobRepository jobRows;
  private final JobService jobs;

  RunControlClient(WorkerRunCall worker, RunRepository runs, JobRepository jobRows, JobService jobs) {
    this.worker = worker;
    this.runs = runs;
    this.jobRows = jobRows;
    this.jobs = jobs;
  }

  /** @param action stop, pause or resume */
  public RunControl control(String workerId, String carteId, String action, String actor) {
    JsonNode a = worker.ask(CONTROL, workerId, carteId, Map.of("action", action));
    String state = a.path("state").asString("");
    if (!a.path("applied").isBoolean() || !STATES.contains(state)) {
      throw CONTROL.unavailable("the answer wasn't readable");
    }
    // Only once the worker has taken it: until then the run, and so its job, may still be going.
    boolean cancelled = action.equals("stop") && (state.equals("stopping") || state.equals("stopped"))
        && cancelJob(workerId, carteId, actor);
    return new RunControl(a.path("applied").asBoolean(), state, cancelled);
  }

  /** The job Tray started this run for ends as cancelled, not as failed. False when there is none, or it has ended. */
  private boolean cancelJob(String workerId, String carteId, String actor) {
    String jobId = runs.find(workerId, carteId).map(RunRepository.RunRow::trayJobId).orElse(null);
    JobRow job = jobId == null ? null : jobRows.find(jobId).orElse(null);
    // A job that was sent again has another run by now.
    if (job == null || !workerId.equals(job.workerId()) || !carteId.equals(job.carteId())) {
      return false;
    }
    try {
      jobs.cancel(jobId, actor);
      return true;
    } catch (ApiException e) {
      return false; // it ended meanwhile
    }
  }
}
