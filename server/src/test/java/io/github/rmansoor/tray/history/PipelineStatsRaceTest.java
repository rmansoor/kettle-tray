package io.github.rmansoor.tray.history;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * CWDI-463: two runs of a new pipeline end at once, each in its own heartbeat's transaction. The second insert of the
 * pipeline's row loses the race; it must count its run with an update and keep its transaction, not fail the heartbeat.
 */
@SpringBootTest
@ActiveProfiles("test")
class PipelineStatsRaceTest {

  @Autowired HistoryRepository history;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcClient jdbc;

  private static HistoryRepository.EndedJob ended(String key) {
    return new HistoryRepository.EndedJob(key, "trans", "repository", "/public/race", "prod", null, "race", "w1",
        Instant.parse("2026-12-30T10:00:00Z"), Instant.parse("2026-12-30T10:01:00Z"));
  }

  @Test
  void aLostRaceForANewPipelinesRowIsCountedAndTheTransactionGoesOn() throws Exception {
    String key = "race-" + UUID.randomUUID();
    CountDownLatch aInserted = new CountDownLatch(1);
    CountDownLatch releaseA = new CountDownLatch(1);
    var a = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
      history.touchStats(ended(key), Instant.parse("2026-12-30T10:01:00Z"));
      aInserted.countDown();
      try {
        releaseA.await(20, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }));
    assertThat(aInserted.await(20, TimeUnit.SECONDS)).isTrue();
    var b = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
      history.touchStats(ended(key), Instant.parse("2026-12-30T10:02:00Z"));
      // the heartbeat goes on in the same transaction after a lost race
      jdbc.sql("SELECT COUNT(*) FROM tray_pipeline_stats").query(Integer.class).single();
    }));
    Thread.sleep(500); // B's insert now waits on A's uncommitted row
    releaseA.countDown();
    a.get(30, TimeUnit.SECONDS);
    b.get(30, TimeUnit.SECONDS);

    assertThat(jdbc.sql("SELECT runs_total FROM tray_pipeline_stats WHERE pipeline_key = ?").param(key)
        .query(Integer.class).single()).isEqualTo(2);
  }
}
