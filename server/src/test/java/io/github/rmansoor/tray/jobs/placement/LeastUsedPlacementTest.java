package io.github.rmansoor.tray.jobs.placement;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision.Candidate;
import io.github.rmansoor.tray.registry.WorkerState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LeastUsedPlacementTest {

  private static final long GiB = 1L << 30;
  private static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
  private final LeastUsedPlacement policy = new LeastUsedPlacement(TrayProperties.Placement.defaults());

  /** 4 slots, 8 cores, 8 GiB heap, no labels, never dispatched to. */
  private static WorkerLoad w(String id, int inUse, double load, long heapUsedGiB) {
    return new WorkerLoad(id, WorkerState.ONLINE, Map.of(), 4, inUse, 0, 8, load, heapUsedGiB * GiB, 8 * GiB, null);
  }

  private static WorkerLoad with(WorkerLoad w, WorkerState state, Map<String, String> labels, int inFlight, Instant last) {
    return new WorkerLoad(w.workerId(), state, labels, w.slots(), w.slotsInUse(), inFlight, w.cpuCores(),
        w.loadAverage(), w.heapUsedBytes(), w.heapMaxBytes(), last);
  }

  private PlacementDecision place(WorkerLoad... workers) {
    return policy.place(Map.of(), List.of(workers), Set.of());
  }

  @Test
  void theWorkerWithTheMostFreeSlotsWins() {
    PlacementDecision d = place(w("busy", 3, 0.5, 2), w("idle", 0, 4.0, 2), w("half", 2, 0.5, 2));
    assertThat(d.workerId()).isEqualTo("idle");
    assertThat(d.candidates()).extracting(Candidate::workerId).containsExactly("idle", "half", "busy");
    assertThat(d.reason()).isEqualTo("idle: 4 of 4 slots free, load 0.50/core, 75% heap free; best of 3 eligible");
  }

  @Test
  void withEqualSlotsTheLowerLoadThenTheMoreFreeHeapWins() {
    assertThat(place(w("hot", 1, 7.9, 2), w("cool", 1, 0.8, 2)).workerId()).isEqualTo("cool");
    assertThat(place(w("full-heap", 1, 0.8, 7), w("roomy", 1, 0.8, 1)).workerId()).isEqualTo("roomy");
    // Load above one per core counts as fully loaded, not worse.
    assertThat(policy.score(w("a", 0, 16, 0))).isEqualTo(policy.score(w("b", 0, 80, 0)));
  }

  @Test
  void aTieGoesToTheWorkerThatWaitedLongestThenTheLowestId() {
    WorkerLoad recent = with(w("a", 0, 1, 1), WorkerState.ONLINE, Map.of(), 0, T0.plusSeconds(60));
    WorkerLoad earlier = with(w("b", 0, 1, 1), WorkerState.ONLINE, Map.of(), 0, T0);
    WorkerLoad never = w("c", 0, 1, 1);
    assertThat(place(recent, earlier, never).workerId()).isEqualTo("c");
    assertThat(place(recent, earlier).workerId()).isEqualTo("b");
    assertThat(place(w("z", 0, 1, 1), w("m", 0, 1, 1)).workerId()).isEqualTo("m");
  }

  @Test
  void onlyOnlineWorkersWithEveryLabelAndAFreeSlotAreEligible() {
    Map<String, String> eu = Map.of("region", "eu-west");
    var draining = with(w("draining", 0, 0, 0), WorkerState.DRAINING, eu, 0, null);
    var stale = with(w("stale", 0, 0, 0), WorkerState.STALE, eu, 0, null);
    var pending = with(w("pending", 0, 0, 0), WorkerState.PENDING, eu, 0, null);
    var us = with(w("us", 0, 0, 0), WorkerState.ONLINE, Map.of("region", "us-east"), 0, null);
    var full = with(w("full", 4, 0, 0), WorkerState.ONLINE, eu, 0, null);
    var refused = with(w("refused", 0, 0, 0), WorkerState.ONLINE, eu, 0, null);
    var ok = with(w("ok", 3, 6, 6), WorkerState.ONLINE, Map.of("region", "eu-west", "tier", "heavy"), 0, null);

    PlacementDecision d = policy.place(eu, List.of(draining, stale, pending, us, full, refused, ok), Set.of("refused"));
    assertThat(d.workerId()).isEqualTo("ok");
    Map<String, String> why = new HashMap<>();
    d.candidates().stream().filter(c -> c.excludedBecause() != null).forEach(c -> why.put(c.workerId(), c.excludedBecause()));
    assertThat(why).containsExactlyInAnyOrderEntriesOf(Map.of(
        "draining", "draining", "stale", "stale", "pending", "pending", "us", "lacks label region=eu-west",
        "full", "no free slot", "refused", "already refused this job"));
    assertThat(d.candidates().get(0).score()).isNotNull();
    assertThat(d.candidates().subList(1, 7)).allSatisfy(c -> assertThat(c.score()).isNull());
  }

  @Test
  void whenNoWorkerFitsTheJobWaitsWithAReason() {
    PlacementDecision none = place();
    assertThat(none.placed()).isFalse();
    assertThat(none.reason()).isEqualTo("no worker is registered");

    var justFilled = with(w("w1", 3, 0, 0), WorkerState.ONLINE, Map.of(), 1, T0);
    PlacementDecision busy = place(justFilled, with(w("w2", 0, 0, 0), WorkerState.DRAINING, Map.of(), 0, null));
    assertThat(busy.workerId()).isNull();
    assertThat(busy.reason()).isEqualTo("no eligible worker: w1 no free slot (1 just dispatched); w2 draining");
  }

  @Test
  void jobsDispatchedSinceTheLastHeartbeatCountAsBusy() {
    // Same heartbeat, but two jobs were just sent to "a": it now has fewer free slots than "b".
    var a = with(w("a", 0, 0.1, 1), WorkerState.ONLINE, Map.of(), 2, T0);
    var b = w("b", 1, 0.1, 1);
    assertThat(a.freeSlots()).isEqualTo(2);
    assertThat(place(a, b).workerId()).isEqualTo("b");
  }

  @Test
  void aWorkerWithoutAHeartbeatIsScoredOnSlotsAlone() {
    var fresh = new WorkerLoad("fresh", WorkerState.ONLINE, Map.of(), 4, 0, 0, 8, null, null, null, null);
    assertThat(policy.score(fresh)).isEqualTo(1.0);
    assertThat(LeastUsedPlacement.describe(fresh)).isEqualTo("4 of 4 slots free");
    assertThat(place(fresh, w("loaded", 0, 4, 4)).workerId()).isEqualTo("fresh");
  }

  @Test
  void theWeightsDecideWhatCounts() {
    var heapOnly = new LeastUsedPlacement(new TrayProperties.Placement(0, 0, 1));
    // "slots" has more free slots but less free heap; with only heap counting it loses.
    var slots = w("slots", 0, 0.1, 7);
    var heap = w("heap", 3, 0.1, 1);
    assertThat(place(slots, heap).workerId()).isEqualTo("slots");
    assertThat(heapOnly.place(Map.of(), List.of(slots, heap), Set.of()).workerId()).isEqualTo("heap");
  }

  @Test
  void aBurstOverIdleWorkersSpreadsEvenly() {
    // 3 identical idle workers, 4 slots each, 9 jobs before any heartbeat: each dispatch adds one in-flight job.
    List<WorkerLoad> workers = new ArrayList<>(List.of(w("w1", 0, 0.5, 2), w("w2", 0, 0.5, 2), w("w3", 0, 0.5, 2)));
    Map<String, Integer> got = new HashMap<>();
    Instant now = T0;
    for (int job = 0; job < 9; job++) {
      PlacementDecision d = policy.place(Map.of(), workers, Set.of());
      got.merge(d.workerId(), 1, Integer::sum);
      now = now.plusMillis(10);
      for (int i = 0; i < workers.size(); i++) {
        WorkerLoad x = workers.get(i);
        if (x.workerId().equals(d.workerId())) {
          workers.set(i, with(x, x.state(), x.labels(), x.inFlight() + 1, now));
        }
      }
    }
    assertThat(got).containsExactlyInAnyOrderEntriesOf(Map.of("w1", 3, "w2", 3, "w3", 3));
    // Three more fill every slot; the 13th has nowhere to go.
    for (int job = 0; job < 3; job++) {
      String id = policy.place(Map.of(), workers, Set.of()).workerId();
      workers.replaceAll(x -> x.workerId().equals(id) ? with(x, x.state(), x.labels(), x.inFlight() + 1, T0) : x);
    }
    assertThat(policy.place(Map.of(), workers, Set.of()).placed()).isFalse();
  }

  @Test
  void weightsMustBeSensible() {
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TrayProperties.Placement(-1, 1, 1))
        .hasMessageContaining("negative");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TrayProperties.Placement(0, 0, 0))
        .hasMessageContaining("above 0");
  }

  // ---- CWDI-333: the memory a job is expected to need

  @Test
  void aWorkerWithRoomForTheExpectedMemoryIsPreferred() {
    WorkerLoad idleButFull = w("idle", 0, 0.1, 7); // best score, 1 GiB left
    WorkerLoad roomy = w("roomy", 2, 0.5, 2);      // 6 GiB left
    PlacementDecision d = policy.place(Map.of(), List.of(idleButFull, roomy), Set.of(), 3 * GiB);
    assertThat(d.workerId()).isEqualTo("roomy");
    assertThat(d.reason()).contains("room for the expected about 3072 MB of memory (estimate)", "which idle lacks");
  }

  @Test
  void withoutRoomAnywhereTheScoreDecidesAndTheJobIsStillPlaced() {
    PlacementDecision d = policy.place(Map.of(), List.of(w("a", 0, 0.1, 7), w("b", 2, 0.5, 7)), Set.of(), 3 * GiB);
    assertThat(d.workerId()).isEqualTo("a");
    assertThat(d.reason()).contains("no worker has room for the expected", "placed by load");
  }

  @Test
  void memoryReservedForJobsJustSentCounts() {
    WorkerLoad a = new WorkerLoad("a", WorkerState.ONLINE, Map.of(), 4, 0, 1, 8, 0.1, 2 * GiB, 8 * GiB, null, 5 * GiB);
    WorkerLoad b = w("b", 2, 0.5, 4);
    assertThat(a.heapRoomBytes()).isEqualTo(GiB);
    assertThat(policy.place(Map.of(), List.of(a, b), Set.of(), 2 * GiB).workerId()).isEqualTo("b");
  }

  @Test
  void withoutAnExpectationPlacementIsAsBefore() {
    WorkerLoad[] ws = {w("idle", 0, 0.1, 7), w("roomy", 2, 0.5, 2)};
    PlacementDecision before = place(ws);
    PlacementDecision now = policy.place(Map.of(), List.of(ws), Set.of(), null);
    assertThat(now.workerId()).isEqualTo(before.workerId()).isEqualTo("idle");
    assertThat(now.reason()).isEqualTo(before.reason());
  }

  @Test
  void aWorkerThatCantReportItsHeapIsNotHeldBack() {
    var fresh = new WorkerLoad("fresh", WorkerState.ONLINE, Map.of(), 4, 0, 0, 8, null, null, null, null);
    assertThat(policy.place(Map.of(), List.of(fresh, w("full", 0, 0.9, 7)), Set.of(), 3 * GiB).workerId())
        .isEqualTo("fresh");
  }

  // --- CWDI-335: resting workers and preferred labels ---

  private static final Instant REST_END = Instant.parse("2026-12-08T10:42:00Z");

  @Test
  void aRestingWorkerIsPassedOverWhileAnotherCanTakeTheJob() {
    var flaky = w("flaky", 0, 0.1, 1).resting(REST_END);
    var steady = w("steady", 3, 0.9, 7);
    PlacementDecision d = place(flaky, steady);
    assertThat(d.workerId()).isEqualTo("steady");
    assertThat(d.candidates()).filteredOn(c -> c.workerId().equals("flaky")).singleElement()
        .extracting(Candidate::excludedBecause).asString().startsWith("resting until 2026-12-08T10:42:00Z");
  }

  @Test
  void aRestingWorkerIsPassedOverEvenWhenTheOtherIsBusy() {
    // the job waits for the steady worker's slot rather than going to the one that keeps failing
    var flaky = w("flaky", 0, 0.1, 1).resting(REST_END);
    var full = w("steady", 4, 0.9, 7);
    PlacementDecision d = place(flaky, full);
    assertThat(d.placed()).isFalse();
    assertThat(d.reason()).contains("flaky resting until").contains("steady no free slot");
  }

  @Test
  void theOnlyWorkerThatCouldTakeTheJobIsUsedThoughItRests() {
    var flaky = with(w("flaky", 0, 0.1, 1), WorkerState.ONLINE, Map.of("zone", "a"), 0, null).resting(REST_END);
    var other = with(w("other", 0, 0.1, 1), WorkerState.ONLINE, Map.of("zone", "b"), 0, null);
    var draining = with(w("draining", 0, 0.1, 1), WorkerState.DRAINING, Map.of("zone", "a"), 0, null);
    PlacementDecision d = policy.place(Map.of("zone", "a"), List.of(flaky, other, draining), Set.of());
    assertThat(d.workerId()).isEqualTo("flaky");
    assertThat(d.reason()).endsWith("; resting until 2026-12-08T10:42:00Z after failed runs, but no other worker can "
        + "take it");
  }

  @Test
  void aWorkerThatAlreadyRefusedTheJobDoesntKeepARestingOneOut() {
    var flaky = w("flaky", 0, 0.1, 1).resting(REST_END);
    var refused = w("refused", 0, 0.1, 1);
    assertThat(policy.place(Map.of(), List.of(flaky, refused), Set.of("refused")).workerId()).isEqualTo("flaky");
  }

  @Test
  void morePreferredLabelsWinBeforeTheScore() {
    var near = with(w("near", 3, 0.8, 6), WorkerState.ONLINE, Map.of("zone", "eu-1", "disk", "ssd"), 0, null);
    var half = with(w("half", 1, 0.3, 2), WorkerState.ONLINE, Map.of("zone", "eu-1"), 0, null);
    var idle = with(w("idle", 0, 0.0, 1), WorkerState.ONLINE, Map.of("zone", "us-1"), 0, null);
    PlacementDecision d = policy.place(Map.of(), Map.of("zone", "eu-1", "disk", "ssd"), List.of(idle, half, near),
        Set.of(), null);
    assertThat(d.workerId()).isEqualTo("near");
    assertThat(d.reason()).contains("; has 2 of 2 preferred labels (disk=ssd, zone=eu-1)");
    // candidates still list the score order within each count, best first
    assertThat(d.candidates()).extracting(Candidate::workerId).containsExactly("near", "half", "idle");
  }

  @Test
  void preferredLabelsNeverKeepAJobFromAWorker() {
    var only = with(w("only", 2, 0.5, 4), WorkerState.ONLINE, Map.of("zone", "us-1"), 0, null);
    PlacementDecision d = policy.place(Map.of(), Map.of("zone", "eu-1"), List.of(only), Set.of(), null);
    assertThat(d.workerId()).isEqualTo("only");
    assertThat(d.reason()).contains("; has 0 of 1 preferred labels");
  }

  @Test
  void amongEquallyPreferredWorkersMemoryRoomAndScoreDecide() {
    var tight = with(w("tight", 0, 0.1, 7), WorkerState.ONLINE, Map.of("zone", "eu-1"), 0, null);
    var roomy = with(w("roomy", 2, 0.5, 1), WorkerState.ONLINE, Map.of("zone", "eu-1"), 0, null);
    var far = with(w("far", 0, 0.0, 0), WorkerState.ONLINE, Map.of("zone", "us-1"), 0, null);
    PlacementDecision d = policy.place(Map.of(), Map.of("zone", "eu-1"), List.of(tight, roomy, far), Set.of(),
        3 * GiB);
    assertThat(d.workerId()).isEqualTo("roomy");
  }
}
