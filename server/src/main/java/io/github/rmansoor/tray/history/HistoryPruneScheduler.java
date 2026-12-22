package io.github.rmansoor.tray.history;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drops pipelines not run for 90 days, every {@code tray.history.prune-interval} (1 h). */
@Component
class HistoryPruneScheduler {

  private final PipelineHistory history;

  HistoryPruneScheduler(PipelineHistory history) {
    this.history = history;
  }

  @Scheduled(fixedDelayString = "${tray.history.prune-interval:1h}", initialDelayString = "${tray.history.prune-interval:1h}")
  void tick() {
    history.prune();
  }
}
