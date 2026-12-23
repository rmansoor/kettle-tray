package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.JobPlugin;
import io.github.rmansoor.tray.api.Dtos.WorkerPlugin;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Whether a worker's plugins (CWDI-364) cover what a job needs (CWDI-365). Steps and job entries are matched by their
 * Kettle id, whichever plugin the worker loaded them from, so a plugin packaged under another id still counts; a plugin
 * the job lists without steps or job entries is matched by its id.
 *
 * <p>A worker that reports no plugins at all (its Tray plugin is older than CWDI-364) isn't checked: Tray can't know
 * what it has. If it lacks a plugin, the run fails as it starts (CWDI-387).
 */
public final class PluginCoverage {

  /** How {@link io.github.rmansoor.tray.jobs.placement.PlacementService} says a worker lacks plugins. */
  public static final String MISSING = "missing plugins: ";

  private PluginCoverage() {}

  /** The ids of the plugins the worker lacks, in the job's order; empty when it has them all or reported none. */
  public static List<String> missing(List<JobPlugin> needed, List<WorkerPlugin> reported) {
    if (needed == null || needed.isEmpty() || reported == null) {
      return List.of();
    }
    Set<String> ids = new HashSet<>();
    Set<String> steps = new HashSet<>();
    Set<String> entries = new HashSet<>();
    for (WorkerPlugin p : reported) {
      ids.add(p.id());
      if (p.steps() != null) {
        steps.addAll(p.steps());
      }
      if (p.jobEntries() != null) {
        entries.addAll(p.jobEntries());
      }
    }
    List<String> out = new ArrayList<>();
    for (JobPlugin p : needed) {
      boolean none = (p.steps() == null || p.steps().isEmpty()) && (p.jobEntries() == null || p.jobEntries().isEmpty());
      boolean has = none ? ids.contains(p.id())
          : (p.steps() == null || steps.containsAll(p.steps())) && (p.jobEntries() == null || entries.containsAll(p.jobEntries()));
      if (!has && !out.contains(p.id())) {
        out.add(p.id());
      }
    }
    return out;
  }

  /** The reason a worker is passed over, or null when nothing is missing. */
  public static String reason(List<String> missing) {
    return missing.isEmpty() ? null : MISSING + String.join(", ", missing);
  }

  /** The plugin ids in a reason made by {@link #reason}; null for any other reason. */
  public static List<String> idsIn(String reason) {
    return reason == null || !reason.startsWith(MISSING) ? null
        : Arrays.asList(reason.substring(MISSING.length()).split(", "));
  }
}
