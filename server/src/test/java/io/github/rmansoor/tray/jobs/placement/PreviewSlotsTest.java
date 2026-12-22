package io.github.rmansoor.tray.jobs.placement;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.jobs.JobRepository.ActiveDispatch;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision.Candidate;
import io.github.rmansoor.tray.registry.WorkerState;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The slots each worker keeps for previews (CWDI-329), which other jobs leave free. */
class PreviewSlotsTest {

  private static WorkerLoad w(String id, int slots, int inUse) {
    return new WorkerLoad(id, WorkerState.ONLINE, Map.of(), slots, inUse, 0, 8, null, null, null, null);
  }

  private static PlacementService keeping(int previewSlots) {
    return new PlacementService(null, null, null, null, null, null, null, previewSlots);
  }

  private static ActiveDispatch preview(String worker) {
    return new ActiveDispatch(worker, null, true, null, true);
  }

  @Test
  void otherJobsLeaveTheKeptSlotsFree() {
    Map<String, String> kept = keeping(1).keptForPreviews(
        List.of(w("idle", 4, 0), w("last-free", 4, 3), w("full", 4, 4)), List.of());
    // An idle worker has room beyond the kept slot; one with only the kept slot free doesn't take other jobs; a full
    // one is busy anyway.
    assertThat(kept).containsOnlyKeys("last-free");
    assertThat(kept.get("last-free")).startsWith("no free slot").contains("1 kept for previews");
  }

  @Test
  void aRunningPreviewUsesUpTheKeptSlot() {
    assertThat(keeping(1).keptForPreviews(List.of(w("a", 4, 3)), List.of(preview("a")))).isEmpty();
    // two kept, one taken by a running preview: of two free slots, one is for other jobs; of one, none is
    assertThat(keeping(2).keptForPreviews(List.of(w("a", 4, 2)), List.of(preview("a")))).isEmpty();
    assertThat(keeping(2).keptForPreviews(List.of(w("a", 4, 3)), List.of(preview("a"))))
        .containsEntry("a", "no free slot (1 kept for previews)");
    assertThat(keeping(2).keptForPreviews(List.of(w("a", 4, 2)), List.of(preview("b"))))
        .as("a preview on another worker doesn't count").containsEntry("a", "no free slot (2 kept for previews)");
  }

  @Test
  void aWorkerAlwaysKeepsOneSlotForOtherJobsAndZeroKeepsNone() {
    assertThat(keeping(1).keptForPreviews(List.of(w("one-slot", 1, 0)), List.of())).isEmpty();
    assertThat(keeping(5).keptForPreviews(List.of(w("two-slots", 2, 1)), List.of()))
        .containsEntry("two-slots", "no free slot (1 kept for previews)");
    assertThat(keeping(5).keptForPreviews(List.of(w("two-slots", 2, 0)), List.of())).isEmpty();
    assertThat(keeping(0).keptForPreviews(List.of(w("a", 4, 3)), List.of())).isEmpty();
  }

  @Test
  void aJobHeldOnlyByTheKeptSlotWaitsAsBusy() {
    Map<String, String> cannot = keeping(1).keptForPreviews(List.of(w("a", 2, 1)), List.of());
    PlacementDecision d = new LeastUsedPlacement(new io.github.rmansoor.tray.config.TrayProperties.Placement(1, 1, 1))
        .place(Map.of(), Map.of(), List.of(w("a", 2, 1)), Set.of(), null, cannot);
    assertThat(d.placed()).isFalse();
    assertThat(d.candidates()).extracting(Candidate::excludedBecause).containsExactly("no free slot (1 kept for previews)");
  }
}
