package io.github.rmansoor.tray.registry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the reaper every {@code tray.reaper.interval} (10 s). Tests turn it off and call the reaper directly. */
@Component
@ConditionalOnProperty(name = "tray.reaper.enabled", havingValue = "true", matchIfMissing = true)
class ReaperScheduler {

  private final Reaper reaper;

  ReaperScheduler(Reaper reaper) {
    this.reaper = reaper;
  }

  @Scheduled(fixedDelayString = "${tray.reaper.interval:10s}", initialDelayString = "${tray.reaper.interval:10s}")
  void tick() {
    reaper.run();
  }
}
