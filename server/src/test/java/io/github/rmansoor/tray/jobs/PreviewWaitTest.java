package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision.Candidate;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import java.util.List;
import org.junit.jupiter.api.Test;

/** CWDI-329: a job held back only by the slots kept for previews waits as busy, not for want of a worker. */
class PreviewWaitTest {

  @Test
  void keptForPreviewsIsBusy() {
    String kept = PlacementService.KEPT_FOR_PREVIEWS.formatted(1);
    PlacementDecision d = new PlacementDecision(null, "no eligible worker", List.of(
        new Candidate("a", null, 1, kept), new Candidate("b", null, 0, "lacks label zone=eu")));
    assertThat(Dispatcher.why(d, null)).isEqualTo(WaitReason.ALL_BUSY);
  }
}
