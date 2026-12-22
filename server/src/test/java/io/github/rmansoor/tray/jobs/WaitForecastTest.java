package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.jobs.WaitForecast.Held;
import io.github.rmansoor.tray.jobs.WaitForecast.Queued;
import io.github.rmansoor.tray.jobs.WaitForecast.Wait;
import io.github.rmansoor.tray.jobs.placement.WorkerLoad;
import io.github.rmansoor.tray.registry.WorkerState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WaitForecastTest {

  private static final long MIN = 60_000;

  private static WorkerLoad worker(String id, int slots, int inUse, Map<String, String> labels) {
    return new WorkerLoad(id, WorkerState.ONLINE, labels, slots, inUse, 0, 8, 0.1, 1L, 8L, null);
  }

  private static Queued job(String id, long lowMin, long highMin) {
    return new Queued(id, Map.of(), lowMin * MIN, highMin * MIN);
  }

  @Test
  void oneWorkerOneSlotIsTheSumOfTheWorkAhead() {
    var w = forecast(List.of(worker("w1", 1, 1, Map.of())), List.of(new Held("w1", 2 * MIN, 5 * MIN)),
        List.of(job("a", 3, 6), job("b", 1, 2)));
    assertThat(w.get("a")).isEqualTo(new Wait(2 * MIN, 5 * MIN, 0));
    assertThat(w.get("b")).isEqualTo(new Wait(5 * MIN, 11 * MIN, 0));
  }

  @Test
  void severalSlotsShareTheWorkAheadInsteadOfAddingItUp() {
    // two workers, three free slots in all: the first three start at once, the fourth when the shortest ends
    var w = forecast(List.of(worker("w1", 2, 0, Map.of()), worker("w2", 1, 0, Map.of())), List.of(),
        List.of(job("a", 10, 20), job("b", 4, 8), job("c", 6, 9), job("d", 1, 1)));
    assertThat(w.get("a").lowMs()).isZero();
    assertThat(w.get("b").lowMs()).isZero();
    assertThat(w.get("c").lowMs()).isZero();
    assertThat(w.get("d")).isEqualTo(new Wait(4 * MIN, 8 * MIN, 0));
  }

  @Test
  void labelsLimitWhichSlotsAJobCanWaitFor() {
    var eu = worker("eu", 1, 0, Map.of("region", "eu"));
    var us = worker("us", 1, 0, Map.of("region", "us"));
    var euJob = new Queued("eu-1", Map.of("region", "eu"), 10 * MIN, 10 * MIN);
    var euNext = new Queued("eu-2", Map.of("region", "eu"), MIN, MIN);
    var nowhere = new Queued("apac", Map.of("region", "apac"), MIN, MIN);
    var w = forecast(List.of(eu, us), List.of(), List.of(euJob, euNext, nowhere));
    assertThat(w.get("eu-2").lowMs()).isEqualTo(10 * MIN); // the free us slot doesn't help it
    assertThat(w).doesNotContainKey("apac");
  }

  @Test
  void workWithoutHistoryLeavesTheHighEndOpen() {
    var w = forecast(List.of(worker("w1", 1, 1, Map.of())), List.of(new Held("w1", null, null)),
        List.of(new Queued("new", Map.of(), null, null), job("b", 1, 2)));
    assertThat(w.get("new")).isEqualTo(new Wait(0, null, 1));
    assertThat(w.get("b")).isEqualTo(new Wait(0, null, 2));
  }

  @Test
  void slotsBusyWithWorkTraySentNoneOfAreOpenAndDrainedWorkersDontCount() {
    var busy = worker("w1", 1, 1, Map.of()); // its heartbeat says busy, Tray sent it nothing
    var drained = new WorkerLoad("w2", WorkerState.DRAINING, Map.of(), 4, 0, 0, 8, 0.1, 1L, 8L, null);
    var w = forecast(List.of(busy, drained), List.of(), List.of(job("a", 1, 1)));
    assertThat(w.get("a")).isEqualTo(new Wait(0, null, 0));
  }

  @Test
  void fiveHundredQueuedJobsOverManyWorkersTakeOnePassAndStayFast() {
    List<WorkerLoad> workers = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      workers.add(worker("w" + i, 4, 2, Map.of("region", i % 2 == 0 ? "eu" : "us")));
    }
    List<Held> held = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      held.add(new Held("w" + (i % 50), (long) i * 1000, (long) i * 2000));
    }
    List<Queued> queue = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      queue.add(new Queued("j" + i, i % 3 == 0 ? Map.of("region", "eu") : Map.of(), 30_000L + i, 60_000L + i));
    }
    long start = System.nanoTime();
    var w = WaitForecast.forecast(workers, held, queue);
    long ms = (System.nanoTime() - start) / 1_000_000;
    assertThat(w).hasSize(500);
    assertThat(w.get("j499").lowMs()).isGreaterThan(w.get("j0").lowMs());
    // one pass per job would take far longer; the wide limit still catches that without flaking on a slow runner
    assertThat(ms).isLessThan(1_000);
  }

  @Test
  void aRestingWorkerCountsOnlyWhenNoOtherWorkerCouldTakeTheJob() {
    // CWDI-335: as placement does. The steady worker is busy for 10 minutes; the resting one is idle.
    var steady = worker("steady", 1, 1, Map.of());
    var resting = worker("flaky", 1, 0, Map.of("zone", "a")).resting(java.time.Instant.parse("2026-12-08T10:42:00Z"));
    var anyJob = new Queued("any", Map.of(), MIN, MIN);
    var zoneA = new Queued("zone-a", Map.of("zone", "a"), MIN, MIN);
    var w = forecast(List.of(steady, resting), List.of(new Held("steady", 10 * MIN, 10 * MIN)), List.of(anyJob, zoneA));
    assertThat(w.get("any").lowMs()).as("waits for steady, not the resting worker").isEqualTo(10 * MIN);
    assertThat(w.get("zone-a").lowMs()).as("only the resting worker has zone=a").isZero();
  }

  private static Map<String, Wait> forecast(List<WorkerLoad> workers, List<Held> held, List<Queued> queue) {
    return WaitForecast.forecast(workers, held, queue);
  }
}
