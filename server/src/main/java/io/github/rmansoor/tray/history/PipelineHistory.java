package io.github.rmansoor.tray.history;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.api.Dtos.Metrics;
import io.github.rmansoor.tray.api.Dtos.RunUsage;
import io.github.rmansoor.tray.history.HistoryRepository.EndedJob;
import io.github.rmansoor.tray.history.HistoryRepository.Usage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tray learns from past runs (CWDI-333): how long a pipeline takes, and estimates of the memory and processor time it
 * uses, so a heavy job goes to a worker with room for it.
 *
 * <p>While a job runs, every heartbeat of its worker adds a sample ({@link #sample}). When the worker reports the job
 * ended, the job's figures join its pipeline's last {@link #KEEP} runs ({@link #ended}). Pipelines not run for
 * {@link #RETENTION} are dropped ({@link #prune}).
 */
@Service
public class PipelineHistory {

  private static final Logger log = LoggerFactory.getLogger(PipelineHistory.class);

  public static final int KEEP = 20;
  public static final Duration RETENTION = Duration.ofDays(90);
  /** Usage rows of jobs that ended without a report are dropped after this. */
  static final Duration USAGE_RETENTION = Duration.ofDays(1);

  private final HistoryRepository repo;
  private final Clock clock;

  public PipelineHistory(HistoryRepository repo, Clock clock) {
    this.repo = repo;
    this.clock = clock;
  }

  /** At submission: the job's pipeline. */
  public void assign(String jobId, String kind, String sourceType, String repository, String path, String sourceId) {
    repo.assignKey(jobId, sourceId, PipelineKey.of(kind, sourceType, repository, path, sourceId));
  }

  /**
   * One heartbeat's figures for every job the worker holds, before the heartbeat's run reports move them: a job that
   * ends in this heartbeat still gets the figures taken at its end. Runs in the heartbeat's transaction.
   */
  public void sample(String workerId, Metrics m, Instant now) {
    if (m == null || m.heapUsedBytes() == null) {
      return;
    }
    List<String> jobs = repo.activeJobs(workerId);
    for (String jobId : jobs) {
      repo.sample(jobId, workerId, jobs.size(), m.cpuProcessMillis(), m.heapUsedBytes(), now);
    }
  }

  /** The worker reported the job ended (FINISHED or FAILED). Runs in the heartbeat's transaction. */
  public void ended(String jobId, String outcome) {
    ended(jobId, outcome, null);
  }

  /**
   * As above, with what the run used when its worker measured it (CWDI-368): its processor time then replaces the
   * estimate, and its allocated memory is kept. Memory held stays an estimate either way.
   */
  public void ended(String jobId, String outcome, RunUsage measured) {
    EndedJob j = repo.endedJob(jobId).orElse(null);
    if (j == null || j.pipelineKey() == null || j.workerId() == null) {
      return; // submitted before CWDI-333
    }
    Instant end = j.endedAt() != null ? j.endedAt() : clock.instant();
    Long duration = j.startedAt() == null ? null : Math.max(0, Duration.between(j.startedAt(), end).toMillis());
    Usage u = repo.usage(jobId, j.workerId()).orElse(null);
    Long cpu = null;
    Long heap = null;
    Double concurrency = null;
    if (u != null && u.samples() >= 2) { // one sample has no rise to measure
      concurrency = Math.max(1.0, (double) u.concurrencySum() / u.samples());
      heap = Math.round(Math.max(0, u.heapPeak() - u.heapFirst()) / concurrency);
      if (u.cpuFirst() != null && u.cpuLast() != null) {
        cpu = Math.round(Math.max(0, u.cpuLast() - u.cpuFirst()) / concurrency);
      } else {
        heap = null; // keep both or neither, so the two estimates rest on the same runs
        concurrency = null;
      }
    }
    boolean cpuMeasured = measured != null && measured.cpuMs() != null;
    if (cpuMeasured) {
      cpu = measured.cpuMs();
    }
    Long allocated = measured == null ? null : measured.allocatedBytes();
    repo.insertRun(j.pipelineKey(), jobId, j.workerId(), outcome, end, duration, cpu, heap, concurrency, cpuMeasured,
        allocated);
    repo.touchStats(j, clock.instant());
    repo.trim(j.pipelineKey(), KEEP);
    repo.deleteUsage(jobId);
  }

  @Transactional(readOnly = true)
  public Expected expectedForJob(String jobId) {
    return repo.pipelineKey(jobId).map(k -> expected(Set.of(k)).get(k)).orElse(null);
  }

  /** What to expect of each pipeline; a pipeline without enough runs is left out. */
  @Transactional(readOnly = true)
  public Map<String, Expected> expected(Collection<String> keys) {
    Map<String, Expected> out = new HashMap<>();
    repo.runs(keys.stream().filter(k -> k != null).distinct().toList()).forEach((k, runs) -> {
      Expected e = Estimator.expect(runs);
      if (e != null) {
        out.put(k, e);
      }
    });
    return out;
  }

  @Transactional
  public int prune() {
    Instant now = clock.instant();
    int pipelines = repo.pruneStats(now.minus(RETENTION));
    int usage = repo.pruneUsage(now.minus(USAGE_RETENTION));
    if (pipelines > 0 || usage > 0) {
      log.debug("dropped {} pipelines not run for {} days and {} left-over usage rows", pipelines,
          RETENTION.toDays(), usage);
    }
    return pipelines;
  }
}
