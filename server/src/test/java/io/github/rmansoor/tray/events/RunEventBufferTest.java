package io.github.rmansoor.tray.events;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.MutableClock;
import io.github.rmansoor.tray.events.RunEventBuffer.Slice;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RunEventBufferTest {

  static final String RUN = "6f1c2d7e-0001-4a1b-8c2d-000000000099";
  static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
  static final Duration NO_WAIT = Duration.ZERO;

  MutableClock clock;
  RunEventBuffer buf;

  @BeforeEach
  void setUp() {
    clock = new MutableClock(T0);
    buf = new RunEventBuffer(clock);
  }

  @Test
  void eventsAreNumberedInOrderFromTheTimeTheBufferStarted() throws Exception {
    buf.push(RUN, List.of(event("status"), event("log"), event("metrics")));
    List<RunEvent> got = buf.read(RUN, 0, NO_WAIT).events();
    long base = T0.toEpochMilli() * 1000;
    assertThat(got).extracting(RunEvent::seq).containsExactly(base, base + 1, base + 2);
    assertThat(got).extracting(RunEvent::kind).containsExactly("status", "log", "metrics");
    assertThat(got).extracting(RunEvent::runId).containsOnly(RUN);
  }

  @Test
  void numbersKeepIncreasingWhenTrayLosesItsBuffers() throws Exception {
    buf.push(RUN, List.of(event("status"), event("log")));
    long last = buf.read(RUN, 0, NO_WAIT).events().get(1).seq();

    // A Tray restart: a new, empty buffer for the same run, a second later.
    clock.advance(Duration.ofSeconds(1));
    RunEventBuffer restarted = new RunEventBuffer(clock);
    restarted.push(RUN, List.of(event("metrics")));
    // A subscriber resuming after the last event it saw still gets the new one.
    List<RunEvent> resumed = restarted.read(RUN, last + 1, NO_WAIT).events();
    assertThat(resumed).hasSize(1);
    assertThat(resumed.get(0).seq()).isGreaterThan(last);
  }

  @Test
  void readFromASequenceReturnsThatEventAndLaterOnes() throws Exception {
    buf.push(RUN, List.of(event("status"), event("log"), event("metrics"), event("end")));
    long base = T0.toEpochMilli() * 1000;
    assertThat(buf.read(RUN, base + 2, NO_WAIT).events()).extracting(RunEvent::kind).containsExactly("metrics", "end");
  }

  @Test
  void rowsAndUnknownKindsAreDropped() throws Exception {
    int stored = buf.push(RUN, List.of(event("rows"), event("unknown"), event("status")));
    assertThat(stored).isEqualTo(1);
    assertThat(buf.read(RUN, 0, NO_WAIT).events()).extracting(RunEvent::kind).containsExactly("status");
  }

  @Test
  void nothingIsAddedAfterTheEnd() throws Exception {
    assertThat(buf.push(RUN, List.of(event("status"), event("end"), event("log")))).isEqualTo(2);
    assertThat(buf.push(RUN, List.of(event("log")))).isZero();
    buf.finalise(RUN, "failed", "late");
    Slice s = buf.read(RUN, 0, NO_WAIT);
    assertThat(s.events()).extracting(RunEvent::kind).containsExactly("status", "end");
    assertThat(s.ended()).isTrue();
  }

  @Test
  void finaliseEndsAStreamTheWorkerDidntEnd() throws Exception {
    buf.push(RUN, List.of(event("status")));
    buf.finalise(RUN, "lost", "worker w1 went OFFLINE while it held the job", "worker_gone");
    Slice s = buf.read(RUN, 0, NO_WAIT);
    RunEvent end = s.events().get(s.events().size() - 1);
    assertThat(end.kind()).isEqualTo("end");
    assertThat(end.data()).containsEntry("state", "lost").containsEntry("synthetic", true)
        .containsEntry("reason", "worker w1 went OFFLINE while it held the job").containsEntry("code", "worker_gone");
    assertThat(s.ended()).isTrue();
  }

  @Test
  void finaliseOfARunWithNoEventsYetLeavesAnEndedStream() throws Exception {
    buf.finalise(RUN, "cancelled", "cancelled by submitter");
    Slice s = buf.read(RUN, 0, NO_WAIT);
    assertThat(s.events()).extracting(RunEvent::kind).containsExactly("end");
    assertThat(s.ended()).isTrue();
  }

  @Test
  void aRequeuedRunGetsAStatusAndItsStreamStaysOpen() throws Exception {
    buf.push(RUN, List.of(event("status")));
    buf.requeued(RUN, "worker w1 went OFFLINE while it held the job", "worker_gone");
    buf.push(RUN, List.of(event("status"))); // the next attempt
    Slice s = buf.read(RUN, 0, NO_WAIT);
    assertThat(s.events()).hasSize(3);
    assertThat(s.events().get(1).data()).containsEntry("state", "requeued").containsEntry("code", "worker_gone");
    assertThat(s.ended()).isFalse();
    buf.requeued("no-such-run", "x", "worker_gone"); // no buffer: nothing to say
    assertThat(buf.has("no-such-run")).isFalse();
  }

  @Test
  void aReaderThatMissedDroppedEventsIsToldHowManyInOrder() throws Exception {
    List<RunEvent> batch = new ArrayList<>();
    for (int i = 0; i < RunEventBuffer.MAX_EVENTS + 10; i++) {
      batch.add(event("log"));
    }
    buf.push(RUN, batch);

    List<RunEvent> got = buf.read(RUN, 0, NO_WAIT).events();
    RunEvent notice = got.get(0);
    assertThat(notice.kind()).isEqualTo("error");
    assertThat(notice.data()).containsEntry("dropped", (long) RunEventBuffer.MAX_EVENTS / 4);
    assertThat(notice.seq()).isEqualTo(got.get(1).seq() - 1);
    for (int i = 0; i < got.size() - 1; i++) {
      assertThat(got.get(i).seq()).isLessThan(got.get(i + 1).seq());
    }
    // Resuming at the oldest kept event: no notice, nothing was missed since.
    assertThat(buf.read(RUN, got.get(1).seq(), NO_WAIT).events().get(0).kind()).isEqualTo("log");
  }

  @Test
  void aReadReturnsAtMostMaxReadAndIsntEndedUntilTheEndIsReturned() throws Exception {
    List<RunEvent> batch = new ArrayList<>();
    for (int i = 0; i < RunEventBuffer.MAX_READ + 5; i++) {
      batch.add(event("log"));
    }
    batch.add(event("end"));
    buf.push(RUN, batch);
    Slice first = buf.read(RUN, 0, NO_WAIT);
    assertThat(first.events()).hasSize(RunEventBuffer.MAX_READ);
    assertThat(first.ended()).isFalse();
    Slice rest = buf.read(RUN, first.events().get(RunEventBuffer.MAX_READ - 1).seq() + 1, NO_WAIT);
    assertThat(rest.events()).hasSize(6);
    assertThat(rest.ended()).isTrue();
  }

  @Test
  void aReadWaitsForTheNextPush() throws Exception {
    buf.open(RUN);
    CompletableFuture<Slice> read = CompletableFuture.supplyAsync(() -> {
      try {
        return buf.read(RUN, 0, Duration.ofSeconds(5));
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    });
    Thread.sleep(50);
    assertThat(read).isNotDone();
    buf.push(RUN, List.of(event("status")));
    assertThat(read.get(2, TimeUnit.SECONDS).events()).extracting(RunEvent::kind).containsExactly("status");
  }

  @Test
  void aReadWithNothingNewReturnsEmptyAfterItsWait() throws Exception {
    buf.open(RUN);
    long start = System.nanoTime();
    Slice s = buf.read(RUN, 0, Duration.ofMillis(100));
    assertThat(s.events()).isEmpty();
    assertThat(s.ended()).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(90));
  }

  @Test
  void anUnknownRunReadsEmptyAtOnce() throws Exception {
    Slice s = buf.read("unknown-run", 0, Duration.ofSeconds(10));
    assertThat(s.events()).isEmpty();
    assertThat(s.ended()).isFalse();
  }

  @Test
  void endedStreamsAreDroppedAfterTheirTtl() throws Exception {
    buf.push(RUN, List.of(event("end")));
    buf.push("other", List.of(event("status")));
    buf.evictExpired(clock.instant().plus(RunEventBuffer.TTL));
    assertThat(buf.size()).isEqualTo(2);
    buf.evictExpired(clock.instant().plus(RunEventBuffer.TTL).plusSeconds(1));
    assertThat(buf.has(RUN)).isFalse();
    assertThat(buf.has("other")).as("a run that hasn't ended is kept").isTrue();
  }

  static RunEvent event(String kind) {
    return new RunEvent(0, RUN, T0.toEpochMilli(), kind, Map.of("type", "run"), Map.of("x", 1));
  }
}
