package io.github.rmansoor.tray.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drops expired metric buckets every {@code tray.metrics.prune-interval} (1 h). */
@Component
class MetricPruneScheduler {

  private static final Logger LOG = LoggerFactory.getLogger(MetricPruneScheduler.class);

  private final MetricService metrics;

  MetricPruneScheduler(MetricService metrics) {
    this.metrics = metrics;
  }

  @Scheduled(fixedDelayString = "${tray.metrics.prune-interval:1h}", initialDelayString = "${tray.metrics.prune-interval:1h}")
  void tick() {
    int dropped = metrics.prune();
    if (dropped > 0) {
      LOG.debug("dropped {} expired metric buckets", dropped);
    }
  }
}
