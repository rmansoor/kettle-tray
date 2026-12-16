package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.RunControl;
import io.github.rmansoor.tray.jobs.RunControlClient;
import io.github.rmansoor.tray.registry.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stops, pauses or resumes any run, whoever started it (CWDI-247). Admin only (SecurityConfig). Every attempt is
 * audited, the refused ones too.
 */
@RestController
class RunControlController {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private final RunControlClient client;

  RunControlController(RunControlClient client) {
    this.client = client;
  }

  @PostMapping("/api/v1/runs/{workerId}/{carteId}/{action:stop|pause|resume}")
  ResponseEntity<RunControl> control(@PathVariable String workerId, @PathVariable String carteId,
      @PathVariable String action, Authentication caller) {
    String outcome = "failed";
    try {
      RunControl done = client.control(workerId, carteId, action, caller.getName());
      outcome = "applied=" + done.applied() + " state=" + done.state();
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(done);
    } catch (ApiException e) {
      outcome = e.code();
      throw e;
    } finally {
      audit.info("run {} worker={} run={} actor={}: {}", action, workerId.replaceAll("\\p{Cntrl}", "?"),
          carteId.replaceAll("\\p{Cntrl}", "?"), caller.getName(), outcome);
    }
  }
}
