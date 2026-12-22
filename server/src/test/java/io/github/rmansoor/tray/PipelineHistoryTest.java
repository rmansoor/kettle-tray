package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.api.Dtos.Metrics;
import io.github.rmansoor.tray.api.Dtos.RunUsage;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.jobs.JobService;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * What Tray learns from past runs (CWDI-333), against the real schema. CI runs it on H2 and on PostgreSQL, so it is
 * also the test of migration V12 on both.
 */
class PipelineHistoryTest extends ApiTestSupport {

  private static final long MiB = 1L << 20;

  @Autowired JobService jobs;
  @Autowired PipelineHistory history;

  private String submit(String path, String id) {
    return jobs.submit(new JobSubmission("trans", new JobSource("repository", path, "prod", id), null, null, null,
        null, null, null, null), "admin").job().jobId();
  }

  /** One run on w1: dispatched, sampled by heartbeats with these heap figures, then ended. */
  private void run(String jobId, String outcome, long seconds, long cpuStep, long... heapMiB) {
    run(jobId, outcome, null, seconds, cpuStep, heapMiB);
  }

  /** The same, with what the worker measured for the run (CWDI-368). */
  private void run(String jobId, String outcome, RunUsage measured, long seconds, long cpuStep, long... heapMiB) {
    Instant start = clock.instant();
    jdbc.sql("UPDATE tray_job SET state = 'RUNNING', worker_id = 'w1', dispatched_at = ?, started_at = ? WHERE job_id = ?")
        .params(start.atOffset(ZoneOffset.UTC), start.atOffset(ZoneOffset.UTC), jobId)
        .update();
    long cpu = 1_000;
    for (long heap : heapMiB) {
      history.sample("w1", new Metrics(heap * MiB, 4096 * MiB, cpu, 0.5, 50, 1L, 1), clock.instant());
      cpu += cpuStep;
      clock.advance(Duration.ofSeconds(seconds / Math.max(1, heapMiB.length)));
    }
    jdbc.sql("UPDATE tray_job SET state = ?, ended_at = ? WHERE job_id = ?")
        .params(outcome, clock.instant().atOffset(ZoneOffset.UTC), jobId)
        .update();
    history.ended(jobId, outcome, measured);
  }

  private Expected expected(String jobId) {
    return jobs.get(jobId).expected();
  }

  @Test
  void afterThreeFinishedRunsANewJobOfThePipelineKnowsWhatToExpect() {
    run(submit("/etl/load.ktr", null), "FINISHED", 60, 500, 100, 400, 300);
    run(submit("/etl/load.ktr", null), "FAILED", 5, 10, 100, 110);
    run(submit("/etl/load.ktr", null), "FINISHED", 90, 500, 100, 500);
    String next = submit("/etl/load.ktr", null);
    assertThat(expected(next)).isNull(); // two finished runs are not enough

    run(submit("/etl/load.ktr", null), "FINISHED", 30, 500, 100, 350);
    Expected e = expected(next);
    assertThat(e).isNotNull();
    assertThat(e.basedOnRuns()).isEqualTo(3);
    assertThat(e.durationMs()).isEqualTo(60_000);
    assertThat(e.p90DurationMs()).isEqualTo(90_000);
    assertThat(e.heapBytes()).isEqualTo(300 * MiB);
    assertThat(e.cpuMs()).isEqualTo(500);
    assertThat(e.basis()).isEqualTo("estimate");
    assertThat(e.cpuBasis()).isEqualTo("estimate");
    assertThat(e.allocatedBytes()).isNull();
    assertThat(expected(submit("/etl/other.ktr", null))).isNull();
    // the usage rows are gone once the runs ended
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_job_usage").query(Integer.class).single()).isZero();
  }

  @Test
  void whenTheWorkerMeasuresARunTrayUsesItsFiguresInsteadOfTheEstimate() {
    // CWDI-368: the worker's heartbeats would make the processor estimate 500 ms; the runs' own figures say otherwise.
    run(submit("/etl/load.ktr", null), "FINISHED", new RunUsage(1_200L, 80 * MiB), 60, 500, 100, 400);
    run(submit("/etl/load.ktr", null), "FINISHED", new RunUsage(1_400L, 90 * MiB), 60, 500, 100, 400);
    run(submit("/etl/load.ktr", null), "FINISHED", new RunUsage(1_300L, 70 * MiB), 60, 500, 100, 400);
    Expected e = expected(submit("/etl/load.ktr", null));
    assertThat(e.cpuMs()).isEqualTo(1_300);
    assertThat(e.cpuBasis()).isEqualTo("measured");
    assertThat(e.cpuBasedOnRuns()).isEqualTo(3);
    assertThat(e.allocatedBytes()).isEqualTo(80 * MiB);
    assertThat(e.allocatedBasedOnRuns()).isEqualTo(3);
    assertThat(e.heapBytes()).isEqualTo(300 * MiB); // memory held stays an estimate
    assertThat(e.basis()).isEqualTo("estimate");
  }

  @Test
  void aShortRunWithoutHeartbeatSamplesStillGetsItsMeasuredProcessorTime() {
    for (long cpu : new long[] {40, 50, 60}) {
      run(submit("/etl/quick.ktr", null), "FINISHED", new RunUsage(cpu, MiB), 1, 0, 100); // one sample: no estimate
    }
    Expected e = expected(submit("/etl/quick.ktr", null));
    assertThat(e.cpuMs()).isEqualTo(50);
    assertThat(e.cpuBasis()).isEqualTo("measured");
    assertThat(e.heapBytes()).isNull();
    assertThat(e.usageBasedOnRuns()).isZero();
  }

  @Test
  void runsFromWorkersThatMeasureAndThatDontMakeAMixedBasis() {
    run(submit("/etl/load.ktr", null), "FINISHED", 60, 500, 100, 400);
    run(submit("/etl/load.ktr", null), "FINISHED", new RunUsage(700L, MiB), 60, 500, 100, 400);
    run(submit("/etl/load.ktr", null), "FINISHED", 60, 500, 100, 400);
    Expected e = expected(submit("/etl/load.ktr", null));
    assertThat(e.cpuBasis()).isEqualTo("mixed");
    assertThat(e.allocatedBytes()).isNull(); // only one run measured it
    assertThat(e.allocatedBasedOnRuns()).isEqualTo(1);
  }

  @Test
  void aStableIdKeepsTheHistoryWhenTheFileIsRenamed() {
    for (int i = 0; i < 3; i++) {
      run(submit("/etl/load.ktr", "file-1"), "FINISHED", 10, 100, 100, 200);
    }
    assertThat(expected(submit("/etl/renamed/load_v2.ktr", "file-1"))).isNotNull();
    assertThat(expected(submit("/etl/load.ktr", null))).isNull(); // no id: keyed by path, a different pipeline
  }

  @Test
  void onlyTheLastTwentyRunsAreKept() {
    for (int i = 0; i < 25; i++) {
      run(submit("/etl/load.ktr", null), "FINISHED", 10, 100, 100, 200);
    }
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_pipeline_run").query(Integer.class).single()).isEqualTo(20);
    assertThat(jdbc.sql("SELECT runs_total FROM tray_pipeline_stats").query(Long.class).single()).isEqualTo(25);
  }

  @Test
  void pipelinesNotRunFor90DaysAreDropped() {
    for (int i = 0; i < 3; i++) {
      run(submit("/etl/old.ktr", null), "FINISHED", 10, 100, 100, 200);
    }
    clock.advance(Duration.ofDays(60));
    for (int i = 0; i < 3; i++) {
      run(submit("/etl/recent.ktr", null), "FINISHED", 10, 100, 100, 200);
    }
    clock.advance(Duration.ofDays(31));
    assertThat(history.prune()).isEqualTo(1);
    assertThat(expected(submit("/etl/old.ktr", null))).isNull();
    assertThat(expected(submit("/etl/recent.ktr", null))).isNotNull();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_pipeline_stats").query(Integer.class).single()).isEqualTo(1);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_pipeline_run").query(Integer.class).single()).isEqualTo(3);
  }

  @Test
  void leftOverUsageOfJobsThatEndedWithoutAReportIsDropped() {
    String lost = submit("/etl/load.ktr", null);
    jdbc.sql("UPDATE tray_job SET state = 'RUNNING', worker_id = 'w1' WHERE job_id = ?").param(lost).update();
    history.sample("w1", new Metrics(100 * MiB, 4096 * MiB, 1L, 0.5, 50, 1L, 1), clock.instant());
    jdbc.sql("UPDATE tray_job SET state = 'LOST' WHERE job_id = ?").param(lost).update();
    clock.advance(Duration.ofDays(2));
    history.prune();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_job_usage").query(Integer.class).single()).isZero();
  }

  // ---- CWDI-336: how long a queued job will probably wait

  private io.github.rmansoor.tray.api.Dtos.ExpectedWait waitOf(java.util.List<io.github.rmansoor.tray.api.Dtos.Job> list,
      String jobId) {
    return list.stream().filter(j -> j.jobId().equals(jobId)).findFirst().orElseThrow().expectedWait();
  }

  @Test
  void queuedJobsShowARangeForTheirWaitFromOnePassOverTheQueue() throws Exception {
    run(submit("/etl/load.ktr", null), "FINISHED", 60, 100, 100, 200, 300);
    run(submit("/etl/load.ktr", null), "FINISHED", 90, 100, 100, 200, 300);
    run(submit("/etl/load.ktr", null), "FINISHED", 30, 100, 100, 200, 300);
    register(registration("w1")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
    // 4 slots, 3 busy with work Tray didn't send: one slot free now, the others free at a time Tray can't tell
    beat("w1", heartbeat(1, 3));
    String a = submit("/etl/load.ktr", null);
    String b = submit("/etl/load.ktr", null);
    String c = submit("/etl/load.ktr", null);

    var list = jobs.list(java.util.List.of(io.github.rmansoor.tray.jobs.JobState.QUEUED), 500);
    assertThat(waitOf(list, a)).isEqualTo(new io.github.rmansoor.tray.api.Dtos.ExpectedWait(0, 0L, 0, "estimate"));
    assertThat(waitOf(list, b)).isEqualTo(new io.github.rmansoor.tray.api.Dtos.ExpectedWait(0, 90_000L, 0, "estimate"));
    assertThat(waitOf(list, c)).isEqualTo(new io.github.rmansoor.tray.api.Dtos.ExpectedWait(0, 180_000L, 0, "estimate"));
    assertThat(jobs.get(b).expectedWait()).isEqualTo(waitOf(list, b));
  }

  @Test
  void listingFiveHundredQueuedJobsStaysFast() throws Exception {
    register(registration("w1")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
    beat("w1", heartbeat(1, 0));
    for (int i = 0; i < 500; i++) {
      submit("/etl/job_" + (i % 25) + ".ktr", null);
    }
    jobs.list(java.util.List.of(io.github.rmansoor.tray.jobs.JobState.QUEUED), 500); // warm up
    long start = System.nanoTime();
    var list = jobs.list(java.util.List.of(io.github.rmansoor.tray.jobs.JobState.QUEUED), 500);
    long ms = (System.nanoTime() - start) / 1_000_000;
    assertThat(list).hasSize(500).allSatisfy(j -> assertThat(j.expectedWait()).isNotNull());
    // one pass per job would take far longer; the wide limit still catches that without flaking on a slow runner
    assertThat(ms).isLessThan(10_000);
  }
}
