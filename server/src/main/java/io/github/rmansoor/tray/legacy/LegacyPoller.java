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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Optional status polling for legacy workers (CWDI-180), on when {@code tray.legacy.poll-interval} is set. Each pass
 * asks every legacy worker's Carte for {@code /kettle/status/?xml=Y} with the {@code tray.carte.*} account, through
 * the worker dialer (so the address rules apply). An answer counts as a heartbeat: it renews the worker's lease and
 * updates its figures. A worker that stops answering goes STALE and then OFFLINE through the reaper, as any other.
 */
@Component
@ConditionalOnProperty(name = "tray.legacy.poll-interval")
public class LegacyPoller {

  private static final Logger log = LoggerFactory.getLogger(LegacyPoller.class);

  private final WorkerRepository workers;
  private final RegistryService registry;
  private final WorkerDialer dialer;
  private final TrayProperties props;
  /** Workers whose last poll failed, so a failure is logged once rather than on every pass. */
  private final Set<String> failing = ConcurrentHashMap.newKeySet();

  LegacyPoller(WorkerRepository workers, RegistryService registry, WorkerDialer dialer, TrayProperties props) {
    this.workers = workers;
    this.registry = registry;
    this.dialer = dialer;
    this.props = props;
    if (props.carte().username().isBlank()) {
      log.warn("tray.legacy.poll-interval is set but tray.carte.username is empty: old Cartes ask for a login on "
          + "/kettle/status/, so polling will likely fail");
    }
  }

  @Scheduled(fixedDelayString = "${tray.legacy.poll-interval}", initialDelayString = "${tray.legacy.poll-interval}")
  void tick() {
    pollAll();
  }

  /** One pass over every legacy worker that hasn't deregistered; returns how many answered. */
  public int pollAll() {
    List<WorkerRow> legacy = workers.findByStates(List.of(WorkerState.PENDING, WorkerState.ONLINE,
        WorkerState.DRAINING, WorkerState.STALE, WorkerState.OFFLINE)).stream().filter(WorkerRow::legacy).toList();
    int answered = 0;
    for (WorkerRow w : legacy) {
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
      if (!props.carte().username().isBlank()) {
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
        log.warn("legacy worker {} at {} didn't answer its status poll: {}", w.workerId(), w.advertisedUrl(),
            e.getMessage());
      }
      return false;
    }
  }
}
