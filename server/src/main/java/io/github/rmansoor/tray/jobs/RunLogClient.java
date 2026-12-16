package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.jobs.WorkerRunCall.Question;
import io.github.rmansoor.tray.registry.RegistryService;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Part of a run's log, from its worker's {@code POST /kettle/trayLog/} (CWDI-230). See {@link WorkerRunCall}. */
@Component
public class RunLogClient {

  /** The most log text the worker's plugin puts in one answer, in UTF-8 bytes. */
  static final int MAX_TEXT = 256 * 1024;
  /** JSON writes one byte of text as up to six, so this fits any honest answer. */
  private static final Question LOG = new Question("log", "run_log", RegistryService.RUN_LOG, "/kettle/trayLog/",
      "CWDI-230", 6 * MAX_TEXT + 4096);

  private final WorkerRunCall worker;

  RunLogClient(WorkerRunCall worker) {
    this.worker = worker;
  }

  /** @param fromLine the previous answer's {@code nextLine}, or 0 for the end of the log */
  public RunLog read(String workerId, String carteId, int fromLine) {
    JsonNode a = worker.ask(LOG, workerId, carteId, Map.of("fromLine", fromLine));
    // Only the fields of the contract, each with the type it must have; anything else from the worker is dropped.
    if (!a.path("text").isString() || !a.path("nextLine").isInt() || a.path("nextLine").asInt() < 0
        || !a.path("truncated").isBoolean() || !a.path("more").isBoolean() || !a.path("running").isBoolean()) {
      throw LOG.unavailable("the answer wasn't a run log");
    }
    String text = a.path("text").asString();
    if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT) {
      throw LOG.unavailable("the answer was too large");
    }
    return new RunLog(text, a.path("nextLine").asInt(), a.path("truncated").asBoolean(), a.path("more").asBoolean(),
        a.path("running").asBoolean());
  }
}
