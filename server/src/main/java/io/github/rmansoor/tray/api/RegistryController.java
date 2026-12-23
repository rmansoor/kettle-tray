package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.Environment;
import io.github.rmansoor.tray.api.Dtos.Heartbeat;
import io.github.rmansoor.tray.api.Dtos.HeartbeatAck;
import io.github.rmansoor.tray.api.Dtos.Lease;
import io.github.rmansoor.tray.api.Dtos.MetricSeries;
import io.github.rmansoor.tray.api.Dtos.Registration;
import io.github.rmansoor.tray.api.Dtos.ServerRunsApproval;
import io.github.rmansoor.tray.api.Dtos.Worker;
import io.github.rmansoor.tray.api.Dtos.WorkerDetail;
import io.github.rmansoor.tray.api.Dtos.WorkerList;
import io.github.rmansoor.tray.metrics.MetricService;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import io.github.rmansoor.tray.registry.WorkerState;
import io.github.rmansoor.tray.security.TrayRoles;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Tray /api/v1, phase 1: registration, heartbeat, deregistration, and the admin reads. */
@RestController
@RequestMapping("/api/v1")
class RegistryController {

  private final RegistryService registry;
  private final MetricService metrics;
  private final PrivateLink link;

  RegistryController(RegistryService registry, MetricService metrics, PrivateLink link) {
    this.link = link;
    this.registry = registry;
    this.metrics = metrics;
  }

  @PostMapping("/workers")
  Lease register(
      @Valid @RequestBody Registration registration,
      @RequestHeader(name = WorkerSecrets.HEADER, required = false) String secret,
      HttpServletRequest request) {
    return registry.register(registration, secret, link.of(request), link.fromThisMachine(request));
  }

  @PutMapping("/workers/{id}/heartbeat")
  HeartbeatAck heartbeat(
      @PathVariable String id,
      @Valid @RequestBody Heartbeat heartbeat,
      @RequestHeader(name = WorkerSecrets.HEADER, required = false) String secret) {
    return registry.heartbeat(id, heartbeat, secret);
  }

  /** The worker deregisters itself; an admin removes an offline worker with force=true. */
  @DeleteMapping("/workers/{id}")
  ResponseEntity<Void> delete(
      @PathVariable String id,
      @RequestParam(defaultValue = "false") boolean force,
      @RequestHeader(name = WorkerSecrets.HEADER, required = false) String secret,
      Authentication auth) {
    boolean admin = TrayRoles.isAdmin(auth);
    if (admin && !force) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "Admins remove workers with force=true.");
    }
    if (!admin && force) {
      throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Workers can't force-remove; deregister without force.");
    }
    if (admin) {
      registry.forceRemove(id, "admin");
    } else {
      registry.deregister(id, secret);
    }
    return ResponseEntity.noContent().build();
  }

  /** An admin drains any worker; a worker drains only itself, with its own secret, before it shuts down. */
  @PostMapping("/workers/{id}/drain")
  Worker drain(
      @PathVariable String id,
      @RequestHeader(name = WorkerSecrets.HEADER, required = false) String secret,
      Authentication auth) {
    return TrayRoles.isAdmin(auth) ? registry.drain(id, "admin") : registry.drainSelf(id, secret);
  }

  @PostMapping("/workers/{id}/approve")
  Worker approve(@PathVariable String id) {
    return registry.approve(id, "admin");
  }

  @PostMapping("/workers/{id}/resume")
  Worker resume(@PathVariable String id) {
    return registry.resume(id, "admin");
  }

  /** Admin: end the worker's rest after failed runs (CWDI-335), so placement uses it again now. */
  @PostMapping("/workers/{id}/clear-rest")
  Worker clearRest(@PathVariable String id) {
    return registry.clearRest(id, "admin");
  }

  /** Admin: forget a worker's secret so its next registration gets a new one. */
  @PostMapping("/workers/{id}/reset-secret")
  ResponseEntity<Void> resetSecret(@PathVariable String id) {
    registry.resetSecret(id, "admin");
    return ResponseEntity.noContent().build();
  }

  /** Admin: approve runs of the Pentaho Server on a worker, for the keys whose fingerprint was compared. */
  @PutMapping("/workers/{id}/server-runs")
  Worker approveServerRuns(@PathVariable String id, @Valid @RequestBody ServerRunsApproval approval) {
    return registry.approveServerRuns(id, approval.fingerprint(), "admin");
  }

  /** Admin: end the approval of server runs on a worker. */
  @DeleteMapping("/workers/{id}/server-runs")
  Worker endServerRuns(@PathVariable String id) {
    // The list is read after the approval's end has committed (CWDI-384).
    return registry.withServerRunsStillGoing(registry.endServerRuns(id, "admin"));
  }

  @GetMapping("/workers")
  WorkerList list(
      @RequestParam(required = false) List<WorkerState> state,
      @RequestParam(required = false) List<String> label,
      @RequestParam(required = false) String q) {
    return new WorkerList(registry.list(state, label, q));
  }

  @GetMapping("/workers/{id}")
  WorkerDetail get(@PathVariable String id) {
    return registry.get(id);
  }

  @GetMapping("/workers/{id}/metrics")
  MetricSeries metrics(
      @PathVariable String id,
      @RequestParam(required = false) Instant from,
      @RequestParam(required = false) Instant to,
      @RequestParam(required = false) String step) {
    return metrics.series(id, from, to, step);
  }

  @GetMapping("/environment")
  Environment environment() {
    return registry.environment();
  }
}
