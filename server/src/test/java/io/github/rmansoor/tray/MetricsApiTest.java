package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.metrics.MetricService;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-176: heartbeats roll up into 1-minute and 1-hour buckets, served at /workers/{id}/metrics. */
class MetricsApiTest extends ApiTestSupport {

  @Autowired MetricService metricService;

  private long seq;

  @BeforeEach
  void worker() throws Exception {
    seq = 0;
    register(registration("w1")).andExpect(status().isOk());
  }

  /** A heartbeat at the current test clock with the given load (-1 = none), heap, slots and threads. */
  private void beatAt(Instant at, double load, long heap, int slots, int threads) throws Exception {
    clock.set(at);
    seq++;
    beat("w1", """
        {"seq":%d,"at":"%s","metrics":{"heapUsedBytes":%d,"heapMaxBytes":8589934592,"loadAverage":%s,
         "threadCount":%d,"uptimeMs":1000,"slotsInUse":%d},"runs":[]}"""
        .formatted(seq, at, heap, load, threads, slots)).andExpect(status().isOk());
  }

  private ResultActions metrics(String query) throws Exception {
    return mvc.perform(get("/api/v1/workers/w1/metrics?" + query).header("Authorization", "Bearer " + ADMIN_TOKEN));
  }

  @Test
  void heartbeatsInTheSameMinuteAreAveragedAndTheirPeaksKept() throws Exception {
    beatAt(T0.plusSeconds(5), 1.0, 1000, 1, 100);
    beatAt(T0.plusSeconds(20), 2.0, 3000, 3, 120);
    beatAt(T0.plusSeconds(35), 3.0, 2000, 2, 110);
    beatAt(T0.plusSeconds(65), 0.5, 500, 0, 90);

    ResultActions r = metrics("from=" + T0 + "&to=" + T0.plusSeconds(300))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerId").value("w1"))
        .andExpect(jsonPath("$.step").value("1m"))
        .andExpect(jsonPath("$.points", hasSize(2)))
        .andExpect(jsonPath("$.points[0].at").value("2026-12-08T10:00:00Z"))
        .andExpect(jsonPath("$.points[0].cpuLoadAvg").value(2.0))
        .andExpect(jsonPath("$.points[0].cpuLoadMax").value(3.0))
        .andExpect(jsonPath("$.points[0].heapUsedAvg").value(2000))
        .andExpect(jsonPath("$.points[0].heapUsedMax").value(3000))
        .andExpect(jsonPath("$.points[0].slotsInUseAvg").value(2.0))
        .andExpect(jsonPath("$.points[0].slotsInUseMax").value(3))
        .andExpect(jsonPath("$.points[0].threadsAvg").value(110.0))
        .andExpect(jsonPath("$.points[0].threadsMax").value(120))
        .andExpect(jsonPath("$.points[1].at").value("2026-12-08T10:01:00Z"))
        .andExpect(jsonPath("$.points[1].heapUsedAvg").value(500));
    assertMatchesResponse("/workers/{id}/metrics", "get", 200, body(r));
  }

  @Test
  void fiveMinuteStepsFoldMinutesExactlyAndHoursComeFromTheHourBuckets() throws Exception {
    // Two beats in minute 0 and one in minute 3: a 5m average is over the 3 beats, not over 2 minute averages.
    beatAt(T0.plusSeconds(10), 1.0, 1000, 1, 100);
    beatAt(T0.plusSeconds(40), 1.0, 1000, 1, 100);
    beatAt(T0.plusSeconds(190), 4.0, 4000, 4, 130);
    beatAt(T0.plusSeconds(3700), 2.0, 2000, 2, 100); // next hour

    metrics("from=" + T0 + "&to=" + T0.plusSeconds(7200) + "&step=5m")
        .andExpect(jsonPath("$.step").value("5m"))
        .andExpect(jsonPath("$.points", hasSize(2)))
        .andExpect(jsonPath("$.points[0].at").value("2026-12-08T10:00:00Z"))
        .andExpect(jsonPath("$.points[0].cpuLoadAvg").value(2.0))
        .andExpect(jsonPath("$.points[0].heapUsedAvg").value(2000))
        .andExpect(jsonPath("$.points[0].slotsInUseMax").value(4))
        .andExpect(jsonPath("$.points[1].at").value("2026-12-08T11:00:00Z"));

    metrics("from=" + T0 + "&to=" + T0.plusSeconds(7200) + "&step=1h")
        .andExpect(jsonPath("$.step").value("1h"))
        .andExpect(jsonPath("$.points", hasSize(2)))
        .andExpect(jsonPath("$.points[0].at").value("2026-12-08T10:00:00Z"))
        .andExpect(jsonPath("$.points[0].threadsAvg").value(110.0))
        .andExpect(jsonPath("$.points[1].at").value("2026-12-08T11:00:00Z"));
  }

  @Test
  void theStepIsRoundedUpForLongRangesAndForRangesPastTheMinuteData() throws Exception {
    beatAt(T0.plusSeconds(10), 1.0, 1000, 1, 100);
    clock.set(T0.plus(Duration.ofDays(1)));

    metrics("from=" + T0.minus(Duration.ofDays(1)) + "&step=1m").andExpect(jsonPath("$.step").value("5m"));
    metrics("from=" + T0 + "&to=" + T0.plusSeconds(3600)).andExpect(jsonPath("$.step").value("1m"));
    metrics("from=" + T0.minus(Duration.ofDays(8)) + "&step=1m").andExpect(jsonPath("$.step").value("1h"));
    clock.set(T0.plus(Duration.ofDays(9)));
    metrics("from=" + T0 + "&to=" + T0.plusSeconds(3600) + "&step=1m")
        .andExpect(jsonPath("$.step").value("1h"))
        .andExpect(jsonPath("$.points", hasSize(1)));
  }

  @Test
  void aWorkerWithoutALoadAverageHasNoLoadFields() throws Exception {
    beatAt(T0.plusSeconds(10), -1, 1000, 1, 100);
    ResultActions r = metrics("from=" + T0)
        .andExpect(jsonPath("$.points[0].heapUsedAvg").value(1000))
        .andExpect(jsonPath("$.points[0].cpuLoadAvg").doesNotExist())
        .andExpect(jsonPath("$.points[0].cpuLoadMax").doesNotExist());
    assertMatchesResponse("/workers/{id}/metrics", "get", 200, body(r));
  }

  @Test
  void expiredBucketsArePruned() throws Exception {
    beatAt(T0.plusSeconds(10), 1.0, 1000, 1, 100);
    clock.set(T0.plus(Duration.ofDays(8)));
    metricService.prune();
    metrics("from=" + T0.minus(Duration.ofDays(1)) + "&step=1h").andExpect(jsonPath("$.points", hasSize(1)));
    org.assertj.core.api.Assertions.assertThat(
        jdbc.sql("SELECT COUNT(*) FROM tray_metric WHERE resolution = 'm'").query(Long.class).single()).isZero();

    clock.set(T0.plus(Duration.ofDays(91)));
    metricService.prune();
    org.assertj.core.api.Assertions.assertThat(
        jdbc.sql("SELECT COUNT(*) FROM tray_metric").query(Long.class).single()).isZero();
  }

  @Test
  void badRangesAreRefusedAndUnknownWorkersAre404() throws Exception {
    metrics("step=1m").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_request"));
    metrics("from=" + T0.plusSeconds(60) + "&to=" + T0).andExpect(status().isBadRequest());
    metrics("from=" + T0.minus(Duration.ofDays(91))).andExpect(status().isBadRequest());
    ResultActions bad = metrics("from=" + T0.minusSeconds(60) + "&step=2m").andExpect(status().isBadRequest());
    io.github.rmansoor.tray.ContractValidator.assertMatches("Error", body(bad));
    mvc.perform(get("/api/v1/workers/nobody/metrics?from=" + T0).header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNotFound());
  }

  @Test
  void onlyAdminsReadMetrics() throws Exception {
    mvc.perform(get("/api/v1/workers/w1/metrics?from=" + T0).header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden());
  }
}
