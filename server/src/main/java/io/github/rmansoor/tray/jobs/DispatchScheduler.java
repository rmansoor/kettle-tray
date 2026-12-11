package io.github.rmansoor.tray.jobs;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the dispatcher every {@code tray.dispatch.interval} (2 s). Tests turn it off and call it directly. */
@Component
@ConditionalOnProperty(name = "tray.dispatch.enabled", havingValue = "true", matchIfMissing = true)
class DispatchScheduler {

  private final Dispatcher dispatcher;

  DispatchScheduler(Dispatcher dispatcher) {
    this.dispatcher = dispatcher;
  }

  @Scheduled(fixedDelayString = "${tray.dispatch.interval:2s}", initialDelayString = "${tray.dispatch.interval:2s}")
  void tick() {
    dispatcher.dispatchOnce();
  }
}
