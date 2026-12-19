package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.RunPage;
import io.github.rmansoor.tray.runs.RunRepository.Filter;
import io.github.rmansoor.tray.runs.RunService;
import io.github.rmansoor.tray.runs.RunState;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Run history across workers (CWDI-175); admin only, under /api/v1/** in SecurityConfig. */
@RestController
@RequestMapping("/api/v1/runs")
class RunController {

  private final RunService runs;

  RunController(RunService runs) {
    this.runs = runs;
  }

  @GetMapping
  RunPage list(
      @RequestParam(required = false) String worker,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String kind,
      @RequestParam(required = false) Instant from,
      @RequestParam(required = false) Instant to,
      @RequestParam(defaultValue = "50") int limit,
      @RequestParam(required = false) String cursor) {
    RunState state;
    try {
      state = status == null ? null : RunState.fromWire(status);
    } catch (IllegalArgumentException e) {
      throw new io.github.rmansoor.tray.registry.ApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
          "invalid_request", "status must be one of waiting, running, paused, stopped, finished, failed, lost");
    }
    return runs.page(new Filter(worker, state, kind, from, to), cursor, limit);
  }
}
