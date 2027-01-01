package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Long runs on workers of their own (CWDI-652). Off until a worker has the label {@code pool=long}; then a long run
 * goes only to such workers, and waits while none of them is online, and other runs never go there. A long or looping
 * run that runs out of memory then takes down only a worker for long runs.
 * <p>
 * A run is long when its submitter tagged it ({@code longRun}), or when its pipeline's last runs (up to 20) took
 * longer than {@code tray.long-runs.hours} at the median.
 */
@Component
public class LongRuns {

  /** The label, and its value, of the workers for long runs. */
  public static final String LABEL = "pool";
  public static final String VALUE = "long";
  /** Why a worker for long runs doesn't take a run that isn't long. */
  public static final String KEPT = "lacks label pool=long: kept for long runs";

  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {};

  /** @param hours a pipeline is a long run when its median run takes longer than this */
  @ConfigurationProperties("tray.long-runs")
  public record Settings(@DefaultValue("4") double hours) {
    public Settings {
      if (!(hours > 0)) {
        throw new IllegalArgumentException("tray.long-runs.hours must be more than 0");
      }
    }

    Duration limit() {
      return Duration.ofMillis(Math.round(hours * 3_600_000));
    }
  }

  private final JobRepository jobs;
  private final PipelineHistory history;
  private final JsonMapper json;
  private final Duration limit;

  public LongRuns(JobRepository jobs, PipelineHistory history, JsonMapper json, Settings settings) {
    this.jobs = jobs;
    this.history = history;
    this.json = json;
    this.limit = settings == null ? Duration.ofHours(4) : settings.limit();
  }

  /** Whether the worker is one for long runs. */
  public boolean inPool(WorkerRow w) {
    if (w.labelsJson() == null) {
      return false;
    }
    Map<String, String> labels = json.readValue(w.labelsJson(), MAP);
    return labels != null && VALUE.equals(labels.get(LABEL));
  }

  /** The workers for long runs, among these. */
  public List<WorkerRow> pool(List<WorkerRow> workers) {
    return workers.stream().filter(w -> w.state() != WorkerState.DEREGISTERED && inPool(w)).toList();
  }

  /** Whether any worker for long runs is online. */
  public static boolean anyOnline(List<WorkerRow> pool) {
    return pool.stream().anyMatch(w -> w.state() == WorkerState.ONLINE);
  }

  /** Whether the job is a long run: tagged, or its pipeline usually runs longer than the limit. */
  public boolean isLong(JobRow job) {
    if (job.longRun()) {
      return true;
    }
    if (job.pipelineKey() == null) {
      return false;
    }
    Expected e = history.expected(List.of(job.pipelineKey())).get(job.pipelineKey());
    return e != null && e.durationMs() > limit.toMillis();
  }

  /**
   * The labels the job needs: those it asked for, and {@code pool=long} for a long run when there are workers for
   * long runs, unless it asked for a {@code pool} itself.
   */
  public static Map<String, String> required(Map<String, String> asked, boolean longRun) {
    if (!longRun || asked.containsKey(LABEL)) {
      return asked;
    }
    Map<String, String> out = new java.util.TreeMap<>(asked);
    out.put(LABEL, VALUE);
    return out;
  }
}
