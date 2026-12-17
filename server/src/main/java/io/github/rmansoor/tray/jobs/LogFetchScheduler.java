package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.runs.KeptLogs.Wanted;
import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Looks for logs to fetch every {@code tray.runs.logs.fetch-interval} (5 s) and gets two at a time (CWDI-250), away from
 * the thread that dispatches jobs and watches leases. Tests turn it off and call the fetcher directly.
 */
@Component
@ConditionalOnProperty(name = "tray.runs.logs.fetch-enabled", havingValue = "true", matchIfMissing = true)
class LogFetchScheduler {

  static final int AT_ONCE = 2;

  private final LogFetcher fetcher;
  private final Semaphore free = new Semaphore(AT_ONCE);
  private final ExecutorService threads = Executors.newFixedThreadPool(AT_ONCE, r -> {
    Thread t = new Thread(r, "run-log-fetch");
    t.setDaemon(true);
    return t;
  });

  LogFetchScheduler(LogFetcher fetcher) {
    this.fetcher = fetcher;
  }

  @Scheduled(fixedDelayString = "${tray.runs.logs.fetch-interval:5s}", initialDelayString = "${tray.runs.logs.fetch-interval:5s}")
  void tick() {
    while (free.tryAcquire()) {
      Optional<Wanted> next = Optional.empty();
      try {
        next = fetcher.claimNext();
      } finally {
        if (next.isEmpty()) {
          free.release();
        }
      }
      if (next.isEmpty()) {
        return;
      }
      Wanted w = next.get();
      threads.execute(() -> {
        try {
          fetcher.fetch(w);
          while (fetcher.fetchNext()) {
            // the next one that is due, without waiting for the next tick
          }
        } finally {
          free.release();
        }
      });
    }
  }

  @PreDestroy
  void stop() {
    threads.shutdownNow();
  }
}
