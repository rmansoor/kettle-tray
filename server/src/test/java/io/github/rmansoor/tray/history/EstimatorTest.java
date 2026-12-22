package io.github.rmansoor.tray.history;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.history.Estimator.PastRun;
import java.util.List;
import org.junit.jupiter.api.Test;

class EstimatorTest {

  private static PastRun ok(long ms) {
    return new PastRun("FINISHED", ms, null, null, null);
  }

  private static PastRun measured(long ms, long cpu, long heap, double concurrency) {
    return new PastRun("FINISHED", ms, cpu, heap, concurrency);
  }

  @Test
  void fewerThanThreeFinishedRunsExpectNothing() {
    assertThat(Estimator.expect(List.of())).isNull();
    assertThat(Estimator.expect(List.of(ok(10), ok(20), new PastRun("FAILED", 5L, null, null, null)))).isNull();
  }

  @Test
  void timesAreTheMedianAndNinetiethPercentileOfFinishedRuns() {
    Expected e = Estimator.expect(List.of(ok(10), ok(40), ok(20), ok(30), ok(1000),
        new PastRun("FAILED", 1L, null, null, null)));
    assertThat(e.durationMs()).isEqualTo(30);
    assertThat(e.p90DurationMs()).isEqualTo(1000);
    assertThat(e.basedOnRuns()).isEqualTo(5);
    assertThat(e.heapBytes()).isNull();
    assertThat(e.cpuMs()).isNull();
    assertThat(e.basis()).isEqualTo("estimate");
  }

  @Test
  void usageNeedsThreeMeasuredRunsAndRunsAloneWeighMore() {
    Expected two = Estimator.expect(List.of(ok(10), measured(10, 100, 500, 1), measured(10, 100, 500, 1)));
    assertThat(two.heapBytes()).isNull();
    assertThat(two.usageBasedOnRuns()).isEqualTo(2);

    // two runs alone at 1,000 MB; three shared runs (4 at once) whose shares read 100 MB: the lone runs decide
    Expected e = Estimator.expect(List.of(measured(10, 900, 1000, 1), measured(10, 900, 1000, 1),
        measured(10, 50, 100, 4), measured(10, 50, 100, 4), measured(10, 50, 100, 4)));
    assertThat(e.heapBytes()).isEqualTo(1000);
    assertThat(e.cpuMs()).isEqualTo(900);
    assertThat(e.usageBasedOnRuns()).isEqualTo(5);
  }

  @Test
  void aStableIdKeepsTheKeyAcrossRenamesAndAPathKeyDoesNot() {
    assertThat(PipelineKey.of("trans", "repository", "prod", "/a/load.ktr", "abc-123"))
        .isEqualTo(PipelineKey.of("trans", "repository", "prod", "/b/renamed.ktr", "abc-123"))
        .hasSize(64);
    assertThat(PipelineKey.of("trans", "file", null, "/a/load.ktr", null))
        .isNotEqualTo(PipelineKey.of("trans", "file", null, "/b/load.ktr", null))
        .isNotEqualTo(PipelineKey.of("job", "file", null, "/a/load.ktr", null));
    assertThat(PipelineKey.of("trans", "file", null, "/a/load.ktr", " "))
        .isEqualTo(PipelineKey.of("trans", "file", null, "/a/load.ktr", null));
  }

  @Test
  void aMeasuredProcessorFigureWeighsFullyEvenOnABusyWorker() {
    // CWDI-368: estimated figures from a busy worker weigh 1/4; the measured ones are the runs' own and weigh 1.
    List<PastRun> runs = List.of(
        new PastRun("FINISHED", 10L, 100L, 10L, 4.0),
        new PastRun("FINISHED", 10L, 100L, 10L, 4.0),
        new PastRun("FINISHED", 10L, 900L, 10L, 4.0, true, 5L),
        new PastRun("FINISHED", 10L, 900L, 10L, 4.0, true, 5L));
    Expected e = Estimator.expect(runs);
    assertThat(e.cpuMs()).isEqualTo(900L);
    assertThat(e.cpuBasis()).isEqualTo("mixed");
    assertThat(e.heapBytes()).isEqualTo(10L);
    assertThat(e.allocatedBytes()).isNull();
  }
}
