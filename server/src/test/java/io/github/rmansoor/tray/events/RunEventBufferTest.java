package io.github.rmansoor.tray.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RunEventBufferTest {

  static final String RUN = "6f1c2d7e-0001-4a1b-8c2d-000000000099";

  RunEventBuffer buf;

  @BeforeEach
  void setUp() {
    buf = new RunEventBuffer();
  }

  // ---- push and sequence ----

  @Test
  void eventsAreSequencedFromZero() throws InterruptedException {
    buf.push(RUN, List.of(event("status"), event("log"), event("metrics")));
    List<RunEvent> got = buf.poll(RUN, 0);
    assertThat(got).hasSize(3);
    assertThat(got.get(0).seq()).isEqualTo(0);
    assertThat(got.get(1).seq()).isEqualTo(1);
    assertThat(got.get(2).seq()).isEqualTo(2);
  }

  @Test
  void pollReturnsOnlyEventsFromSeq() throws InterruptedException {
    buf.push(RUN, List.of(event("status"), event("log"), event("end")));
    List<RunEvent> got = buf.poll(RUN, 1);
    assertThat(got).hasSize(2);
    assertThat(got.get(0).seq()).isEqualTo(1);
  }

  @Test
  void pollReturnsEmptyListForUnknownRun() throws InterruptedException {
    // Should return quickly (no blocking) because the run doesn't exist.
    List<RunEvent> got = buf.poll("unknown-run", 0);
    assertThat(got).isEmpty();
  }

  @Test
  void rowsEventsAreRejected() throws InterruptedException {
    buf.push(RUN, List.of(new RunEvent(0, RUN, now(), "rows", null, Map.of("x", "y"))));
    // The push came back but nothing was stored.
    assertThat(buf.poll(RUN, 0)).isEmpty();
  }

  @Test
  void unknownKindIsRejected() throws InterruptedException {
    buf.push(RUN, List.of(new RunEvent(0, RUN, now(), "unknown", null, null)));
    assertThat(buf.poll(RUN, 0)).isEmpty();
  }

  // ---- end and finalise ----

  @Test
  void endEventMarksBufferEnded() throws InterruptedException {
    buf.push(RUN, List.of(event("status"), event("end")));
    assertThat(buf.isEnded(RUN)).isTrue();
  }

  @Test
  void finaliseInsertsEndEventWhenWorkerNeverSentOne() throws InterruptedException {
    buf.register(RUN, "alice");
    buf.push(RUN, List.of(event("status"), event("log")));
    buf.finalise(RUN, "finished");

    assertThat(buf.isEnded(RUN)).isTrue();
    List<RunEvent> events = buf.poll(RUN, 0);
    RunEvent last = events.get(events.size() - 1);
    assertThat(last.kind()).isEqualTo("end");
    assertThat(last.data()).containsEntry("state", "finished");
    assertThat(last.data()).containsEntry("synthetic", true);
  }

  @Test
  void finaliseIsIdempotent() throws InterruptedException {
    buf.register(RUN, "alice");
    buf.push(RUN, List.of(event("end")));
    buf.finalise(RUN, "finished"); // should not throw or add another event
    assertThat(buf.poll(RUN, 0).stream().filter(e -> "end".equals(e.kind())).count()).isEqualTo(1);
  }

  // ---- access control ----

  @Test
  void submittedByIsReturnedAfterRegister() {
    buf.register(RUN, "alice");
    assertThat(buf.submittedBy(RUN)).isEqualTo("alice");
  }

  @Test
  void submittedByIsNullForUnregisteredRun() {
    assertThat(buf.submittedBy("not-registered")).isNull();
  }

  // ---- buffer limits ----

  @Test
  void bufferDropsOldestEventsWhenFull() throws InterruptedException {
    buf.register(RUN, "alice");
    List<RunEvent> batch = new ArrayList<>();
    for (int i = 0; i < RunEventBuffer.MAX_EVENTS + 10; i++) {
      batch.add(event("log"));
    }
    buf.push(RUN, batch);
    // Should not throw and buffer size shouldn't exceed MAX_EVENTS.
    List<RunEvent> got = buf.poll(RUN, 0);
    assertThat(got.size()).isLessThanOrEqualTo(RunEventBuffer.MAX_EVENTS);
    // A gap notice should be present.
    assertThat(got.stream().anyMatch(e -> "error".equals(e.kind()))).isTrue();
  }

  @Test
  void pollReturnsAtMostMaxPollEvents() throws InterruptedException {
    buf.register(RUN, "alice");
    List<RunEvent> batch = new ArrayList<>();
    for (int i = 0; i < RunEventBuffer.MAX_POLL + 50; i++) {
      batch.add(event("log"));
    }
    buf.push(RUN, batch);
    List<RunEvent> got = buf.poll(RUN, 0);
    assertThat(got.size()).isLessThanOrEqualTo(RunEventBuffer.MAX_POLL);
  }

  // ---- resume / gaps ----

  @Test
  void pollFromMidStreamReturnsOnlyLatestEvents() throws InterruptedException {
    buf.push(RUN, List.of(event("status"), event("log"), event("metrics"), event("end")));
    List<RunEvent> got = buf.poll(RUN, 2);
    assertThat(got).hasSize(2);
    assertThat(got.get(0).seq()).isEqualTo(2);
    assertThat(got.get(1).seq()).isEqualTo(3);
  }

  // ---- long-poll wakes on new events ----

  @Test
  void pollBlocksUntilEventArrives() throws InterruptedException {
    buf.register(RUN, "alice");
    AtomicReference<List<RunEvent>> result = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(1);

    Thread poller = new Thread(() -> {
      try {
        started.countDown();
        result.set(buf.poll(RUN, 0));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        done.countDown();
      }
    });
    poller.start();
    started.await();
    Thread.sleep(20); // Let the poller enter wait.
    buf.push(RUN, List.of(event("status")));
    assertThat(done.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS)).isTrue();
    assertThat(result.get()).hasSize(1);
    assertThat(result.get().get(0).kind()).isEqualTo("status");
    poller.join(500);
  }

  // ---- expiry ----

  @Test
  void expiredBuffersAreRemovedByEvictExpired() throws InterruptedException {
    buf.register(RUN, "alice");
    buf.push(RUN, List.of(event("end")));
    assertThat(buf.size()).isEqualTo(1);
    // Set endedAt in the past beyond TTL.
    RunEventBuffer.Buffer internal = buf.buffers.get(RUN);
    internal.endedAt = Instant.now().minus(RunEventBuffer.TTL).minusSeconds(1);
    buf.evictExpired(Instant.now());
    assertThat(buf.size()).isEqualTo(0);
  }

  @Test
  void activeBufferIsNotEvicted() {
    buf.register(RUN, "alice");
    buf.push(RUN, List.of(event("status")));
    buf.evictExpired(Instant.now());
    assertThat(buf.size()).isEqualTo(1);
  }

  // ---- worker disappears mid-run ----

  @Test
  void workerDisappearsMidRunProducesFinalEndEvent() throws InterruptedException {
    buf.register(RUN, "alice");
    buf.push(RUN, List.of(event("status"), event("log")));
    // Simulate the worker going offline (JobTracker calls finalise with "failed").
    buf.finalise(RUN, "failed");

    List<RunEvent> events = buf.poll(RUN, 0);
    assertThat(events.stream().anyMatch(e -> "end".equals(e.kind()) && "failed".equals(e.data().get("state"))))
        .isTrue();
    assertThat(buf.isEnded(RUN)).isTrue();
  }

  // ---- helpers ----

  static RunEvent event(String kind) {
    return new RunEvent(0, RUN, System.currentTimeMillis(), kind, null, Map.of("x", 1));
  }

  static long now() {
    return System.currentTimeMillis();
  }
}
