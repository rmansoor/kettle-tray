package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.events.RunEventBuffer;
import io.github.rmansoor.tray.runs.RunService;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies the lease rules. A live worker whose lease has ended goes OFFLINE; an ONLINE or DRAINING
 * worker that missed {@code staleAfterMissedHeartbeats} beats goes STALE. Each move is a
 * compare-and-set on the state, so a heartbeat that lands at the same moment wins.
 *
 * <p>After Tray starts, no worker is judged on silence from before the start (CWDI-433): while Tray was down its
 * workers kept their runs but couldn't beat, so their last heartbeat and lease are as old as the outage. Their silence
 * counts from Tray's start, and their lease lasts at least one lease past it; a worker that doesn't come back is still
 * STALE and then OFFLINE that long after the start.
 */
@Component
public class Reaper {

  private static final Logger log = LoggerFactory.getLogger(Reaper.class);

  private final WorkerRepository repo;
  private final TrayProperties props;
  private final Clock clock;
  private final RunService runs;
  private final RunEventBuffer eventBuffer;
  /** When this Tray started: the earliest moment a worker's silence counts from. */
  private final Instant startedAt;

  public Reaper(WorkerRepository repo, TrayProperties props, Clock clock, RunService runs,
      RunEventBuffer eventBuffer) {
    this.runs = runs;
    this.repo = repo;
    this.props = props;
    this.clock = clock;
    this.eventBuffer = eventBuffer;
    this.startedAt = clock.instant();
  }

  private WorkerRestarts restarts;

  /** Restarts that never finished end as failed in the same pass (CWDI-459). */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setRestarts(WorkerRestarts restarts) {
    this.restarts = restarts;
  }

  /** One pass; returns the number of workers moved. */
  @Transactional
  public int run() {
    Instant now = clock.instant();
    int moved = 0;
    List<WorkerRow> live = repo.findByStates(
        List.of(WorkerState.PENDING, WorkerState.ONLINE, WorkerState.DRAINING, WorkerState.STALE));
    for (WorkerRow w : live) {
      if (w.legacy() && w.leaseExpiresAt() == null) {
        continue; // a <masters> registration with no status polling (CWDI-180): nothing to time out
      }
      Instant leaseEnd = w.leaseExpiresAt() == null ? null : later(w.leaseExpiresAt(), startedAt.plus(props.lease()));
      Instant lastSeen = later(w.lastSeenAt(), startedAt);
      if (leaseEnd != null && !leaseEnd.isAfter(now)) {
        moved += move(w, WorkerState.OFFLINE, "lease expired", now);
      } else if ((w.state() == WorkerState.ONLINE || w.state() == WorkerState.DRAINING)
          && !lastSeen.plus(props.staleAfter()).isAfter(now)) {
        moved += move(w, WorkerState.STALE, "missed " + props.staleAfterMissedHeartbeats() + " heartbeats", now);
      }
    }
    runs.loseRunsOfGoneWorkers(props.runs().lostAfter(), now);
    if (restarts != null) {
      restarts.giveUp(now); // CWDI-459
    }
    int purged = repo.deleteEventsBefore(now.minus(props.eventRetention()));
    if (purged > 0) {
      log.debug("purged {} worker events older than {}", purged, props.eventRetention());
    }
    int runsPurged = runs.purgeUpdatedBefore(now.minus(props.runs().retention()));
    if (runsPurged > 0) {
      log.debug("purged {} runs older than {} days", runsPurged, props.runs().retentionDays());
    }
    // Expire event buffers for finished runs (CWDI-209).
    eventBuffer.evictExpired(now);
    return moved;
  }

  private static Instant later(Instant a, Instant b) {
    return a.isAfter(b) ? a : b;
  }

  private int move(WorkerRow w, WorkerState to, String reason, Instant now) {
    if (!repo.compareAndSetState(w.workerId(), w.state(), to)) {
      return 0;
    }
    repo.insertEvent(w.workerId(), now, w.state(), to, reason, "reaper");
    log.info("worker {} {} -> {} ({})", w.workerId(), w.state(), to, reason);
    return 1;
  }
}
