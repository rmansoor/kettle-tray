package io.github.rmansoor.tray.jobs;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the supervisor (CWDI-190), then the dispatcher, every {@code tray.dispatch.interval} (2 s). Tests turn it off and call it directly. */
@Component
@ConditionalOnProperty(name = "tray.dispatch.enabled", havingValue = "true", matchIfMissing = true)
class DispatchScheduler {

  private final Dispatcher dispatcher;
  private final JobSupervisor supervisor;

  DispatchScheduler(Dispatcher dispatcher, JobSupervisor supervisor) {
    this.dispatcher = dispatcher;
    this.supervisor = supervisor;
  }

  @Scheduled(fixedDelayString = "${tray.dispatch.interval:2s}", initialDelayString = "${tray.dispatch.interval:2s}")
  void tick() {
    supervisor.superviseOnce();
    dispatcher.dispatchOnce();
  }
}
