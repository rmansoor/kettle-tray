package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.registry.RegistryService.SlotsFreed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Runs the supervisor (CWDI-190), then the dispatcher, every {@code tray.dispatch.interval} (2 s), and the dispatcher
 * also as soon as a heartbeat frees slots (CWDI-341), so a worker doesn't wait for the next pass. Only one pass runs at
 * a time, and requests that come during a pass lead to one more pass. Tests turn it off and call it directly.
 */
@Component
@ConditionalOnProperty(name = "tray.dispatch.enabled", havingValue = "true", matchIfMissing = true)
class DispatchScheduler {

  private static final Logger log = LoggerFactory.getLogger(DispatchScheduler.class);

  private final Dispatcher dispatcher;
  private final JobSupervisor supervisor;
  private final ReentrantLock pass = new ReentrantLock();
  private final AtomicBoolean wanted = new AtomicBoolean();
  private final ExecutorService atOnce = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "dispatch-at-once");
    t.setDaemon(true);
    return t;
  });

  DispatchScheduler(Dispatcher dispatcher, JobSupervisor supervisor) {
    this.dispatcher = dispatcher;
    this.supervisor = supervisor;
  }

  @Scheduled(fixedDelayString = "${tray.dispatch.interval:2s}", initialDelayString = "${tray.dispatch.interval:2s}")
  void tick() {
    pass.lock();
    try {
      supervisor.superviseOnce();
      dispatcher.dispatchOnce();
    } finally {
      pass.unlock();
    }
  }

  /** After the heartbeat's transaction, so the pass sees the slots it freed. */
  @TransactionalEventListener(fallbackExecution = true)
  void onSlotsFreed(SlotsFreed freed) {
    if (wanted.compareAndSet(false, true)) {
      try {
        atOnce.execute(this::dispatchNow);
      } catch (java.util.concurrent.RejectedExecutionException e) {
        wanted.set(false); // shutting down
      }
    }
  }

  private void dispatchNow() {
    pass.lock();
    try {
      wanted.set(false); // a request from now on gets a pass of its own
      dispatcher.dispatchOnce();
    } catch (RuntimeException e) {
      log.error("dispatching after a heartbeat failed; the next regular pass tries again", e);
    } finally {
      pass.unlock();
    }
  }

  @PreDestroy
  void stop() {
    atOnce.shutdownNow();
  }
}
