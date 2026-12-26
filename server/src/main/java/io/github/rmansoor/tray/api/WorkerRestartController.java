package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.WorkerReachable;
import io.github.rmansoor.tray.api.Dtos.WorkerRestartStarted;
import io.github.rmansoor.tray.registry.WorkerRestarts;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * An admin restarts a worker in place from the Tray page (CWDI-459), or asks whether an OFFLINE worker still answers.
 * Admin only (SecurityConfig). Every ask is audited with who asked, and how it ended.
 */
@RestController
class WorkerRestartController {

  private final WorkerRestarts restarts;

  WorkerRestartController(WorkerRestarts restarts) {
    this.restarts = restarts;
  }

  @PostMapping("/api/v1/workers/{id}/restart")
  ResponseEntity<WorkerRestartStarted> restart(@PathVariable String id, Authentication caller) {
    return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
        .body(restarts.restart(id, caller.getName()));
  }

  @GetMapping("/api/v1/workers/{id}/reachable")
  ResponseEntity<WorkerReachable> reachable(@PathVariable String id) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(restarts.reachable(id));
  }
}
