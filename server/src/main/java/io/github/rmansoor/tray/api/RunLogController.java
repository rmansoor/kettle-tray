package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.jobs.RunLogClient;
import io.github.rmansoor.tray.registry.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Part of a run's log, fetched from its worker on request (CWDI-230). Admin only, as the run history is
 * (SecurityConfig): a log covers runs Tray didn't start and can hold credentials. Never cached; errors get Spring
 * Security's {@code no-store}.
 */
@RestController
class RunLogController {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private final RunLogClient client;

  RunLogController(RunLogClient client) {
    this.client = client;
  }

  @GetMapping("/api/v1/runs/{workerId}/{carteId}/log")
  ResponseEntity<RunLog> log(@PathVariable String workerId, @PathVariable String carteId,
      @RequestParam(defaultValue = "0") int fromLine, Authentication caller) {
    if (fromLine < 0) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "fromLine must be at least 0");
    }
    RunLog page = client.read(workerId, carteId, fromLine);
    audit.info("run log read worker={} run={} fromLine={} actor={}", workerId,
        carteId.replaceAll("\\p{Cntrl}", "?"), fromLine, caller.getName()); // a worker chose the id; keep it on one line
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
  }
}
