package io.github.rmansoor.tray.legacy;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

/**
 * Optional status polling for legacy workers (CWDI-180), on when {@code tray.legacy.poll-interval} is set. Each pass
 * asks every legacy worker's Carte for {@code /kettle/status/?xml=Y} with the {@code tray.carte.*} account, through
 * the worker dialer (so the address rules apply). An answer counts as a heartbeat: it renews the worker's lease and
 * updates its figures. A worker that stops answering goes STALE and then OFFLINE through the reaper, as any other.
 *
 * <p>Registering a legacy worker takes only the shared {@code tray.legacy.*} login, which sits in plain text in every
 * old Carte's config, so a legacy worker's address can't be trusted with the {@code tray.carte.*} login by itself:
 * <ul>
 *   <li>polling doesn't start unless {@code tray.workers.allowed-cidrs} says where workers live;</li>
 *   <li>a worker that still needs an admin's approval ({@code tray.approval-required}) isn't polled;</li>
 *   <li>the login isn't sent over {@code http://} unless {@code tray.legacy.poll-allow-http=true};</li>
 *   <li>the dialer never follows redirects, so a worker can't pass the login on.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "tray.legacy.poll-interval")
public class LegacyPoller implements SchedulingConfigurer {

  private static final Logger log = LoggerFactory.getLogger(LegacyPoller.class);

  private final WorkerRepository workers;
  private final RegistryService registry;
  private final WorkerDialer dialer;
  private final TrayProperties props;
  private final LegacyProperties legacy;
  /** False when no worker ranges are set: nothing is scheduled and nothing is polled. */
  private final boolean enabled;
  /** Workers whose last poll failed, so a failure is logged once rather than on every pass. */
  private final Set<String> failing = ConcurrentHashMap.newKeySet();

  LegacyPoller(WorkerRepository workers, RegistryService registry, WorkerDialer dialer, TrayProperties props,
      LegacyProperties legacy) {
    this.workers = workers;
    this.registry = registry;
    this.dialer = dialer;
    this.props = props;
    this.legacy = legacy;
    this.enabled = !props.workers().allowedCidrs().isEmpty();
    if (!enabled) {
      log.error("Legacy status polling is OFF: tray.legacy.poll-interval is set but tray.workers.allowed-cidrs is "
          + "empty. Polling sends the tray.carte login to the address each legacy worker registered, so Tray needs to "
          + "know which addresses are workers. Set tray.workers.allowed-cidrs to your worker subnets to turn it on");
      return;
    }
    if (!hasLogin()) {
      log.warn("tray.legacy.poll-interval is set but tray.carte.username is empty: old Cartes ask for a login on "
          + "/kettle/status/, so polling will likely fail");
    } else if (legacy.pollAllowHttp()) {
      log.warn("tray.legacy.poll-allow-http is on: the tray.carte login goes unencrypted to legacy workers with an "
          + "http:// address, and anyone on that network path can read it");
    }
  }

  /** Schedules the polling, or nothing at all when it may not run. */
  @Override
  public void configureTasks(ScheduledTaskRegistrar tasks) {
    if (enabled && legacy.pollInterval() != null) {
      tasks.addFixedDelayTask(new FixedDelayTask(this::pollAll, legacy.pollInterval(), legacy.pollInterval()));
    }
  }

  /** One pass over every approved legacy worker that hasn't deregistered; returns how many answered. */
  public int pollAll() {
    if (!enabled) {
      return 0;
    }
    // An unapproved worker is PENDING, but can be STALE or OFFLINE too, so the approval decides, not the state.
    List<WorkerRow> rows = workers.findByStates(List.of(WorkerState.ONLINE, WorkerState.DRAINING, WorkerState.STALE,
        WorkerState.OFFLINE)).stream().filter(w -> w.legacy() && w.approved()).toList();
    int answered = 0;
    for (WorkerRow w : rows) {
      if (poll(w)) {
        answered++;
      }
    }
    return answered;
  }

  private boolean poll(WorkerRow w) {
    try {
      WorkerTarget target = dialer.target(w.advertisedUrl());
      HttpGet get = new HttpGet(target.resolve("/kettle/status/?xml=Y"));
      if (hasLogin()) {
        if (!legacy.pollAllowHttp() && !"https".equalsIgnoreCase(target.baseUri().getScheme())) {
          throw new java.io.IOException("its address isn't https, and Tray doesn't send the tray.carte login "
              + "unencrypted unless tray.legacy.poll-allow-http=true");
        }
        get.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(
            (props.carte().username() + ":" + props.carte().password()).getBytes(StandardCharsets.UTF_8)));
      }
      CarteServerStatus status = dialer.execute(target, get, response -> {
        if (response.getCode() != 200) {
          throw new java.io.IOException("HTTP " + response.getCode());
        }
        byte[] body = response.getEntity() == null ? new byte[0]
            : response.getEntity().getContent().readNBytes(CarteServerStatus.MAX_BYTES + 1);
        if (body.length > CarteServerStatus.MAX_BYTES) {
          throw new java.io.IOException("status answer over " + CarteServerStatus.MAX_BYTES + " bytes");
        }
        return CarteServerStatus.parse(body);
      });
      registry.legacyStatus(w.workerId(), status);
      if (failing.remove(w.workerId())) {
        log.info("legacy worker {} answers its status poll again", w.workerId());
      }
      return true;
    } catch (Exception e) {
      if (failing.add(w.workerId())) {
        log.warn("legacy worker {} at {} failed its status poll: {}", w.workerId(), w.advertisedUrl(),
            e.getMessage());
      }
      return false;
    }
  }

  private boolean hasLogin() {
    return !props.carte().username().isBlank();
  }
}
