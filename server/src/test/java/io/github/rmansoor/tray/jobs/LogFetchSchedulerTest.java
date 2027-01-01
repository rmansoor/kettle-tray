package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.runs.KeptLogs.Wanted;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LogFetchSchedulerTest {

  @Test
  void fetchesTwoAtOnceAndNoMore() throws Exception {
    AtomicInteger left = new AtomicInteger(5);
    AtomicInteger running = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();
    CountDownLatch done = new CountDownLatch(5);
    CountDownLatch bothIn = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    LogFetchScheduler s = new LogFetchScheduler(new LogFetcher(null, null, null, null, null) {
      @Override
      Optional<Wanted> claimNext() {
        return left.getAndUpdate(n -> Math.max(0, n - 1)) > 0 ? Optional.of(new Wanted("w", "c", null)) : Optional.empty();
      }

      @Override
      public boolean fetchNext() {
        Optional<Wanted> next = claimNext();
        next.ifPresent(this::fetch);
        return next.isPresent();
      }

      @Override
      void fetch(Wanted w) {
        most.accumulateAndGet(running.incrementAndGet(), Math::max);
        bothIn.countDown();
        try {
          go.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        running.decrementAndGet();
        done.countDown();
      }
    });
    s.tick();
    s.tick(); // comes back at once while both are busy
    assertThat(bothIn.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(left.get()).isEqualTo(3);
    go.countDown();
    assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(most.get()).isEqualTo(2);
    s.stop();
  }
}
