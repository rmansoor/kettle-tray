package io.github.rmansoor.tray.jobs;

import java.util.Map;
import java.util.TreeMap;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Fair sharing (CWDI-334): one person or project can't fill the workers for everybody else.
 *
 * @param fairOrder within one priority, the queue takes turns between owners: next is the job whose owner has the
 *     fewest jobs running or ahead of it, then the oldest. Off: strictly first come, first served
 * @param maxRunningPerOwner the most jobs one owner may have dispatched or running at once; 0 for no limit
 * @param maxRunningPerProject the same for one project; 0 for no limit. Jobs without a project have no project limit
 * @param projects a limit for a named project in place of {@code maxRunningPerProject}, e.g.
 *     {@code tray.fairness.projects.finance=10}; 0 for no limit
 * @param submitOnBehalf the callers that may name a job's owner and project: {@code admin} (the admin token, which the
 *     Pentaho Server holds), {@code submitter} (the default submit token) or a named submit token. From anyone else
 *     both are ignored, so nobody can dodge the per-owner limit or take another person's turn
 */
@ConfigurationProperties("tray.fairness")
public record FairnessProperties(
    @DefaultValue("true") boolean fairOrder,
    @DefaultValue("0") int maxRunningPerOwner,
    @DefaultValue("0") int maxRunningPerProject,
    @DefaultValue Map<String, Integer> projects,
    @DefaultValue("admin") java.util.List<String> submitOnBehalf) {

  public FairnessProperties {
    if (maxRunningPerOwner < 0 || maxRunningPerProject < 0) {
      throw new IllegalArgumentException("tray.fairness limits can't be negative; 0 means no limit");
    }
    Map<String, Integer> p = new TreeMap<>();
    if (projects != null) {
      projects.forEach((name, limit) -> {
        if (limit == null || limit < 0) {
          throw new IllegalArgumentException("tray.fairness.projects." + name + " must be 0 (no limit) or more");
        }
        p.put(name, limit);
      });
    }
    projects = java.util.Collections.unmodifiableMap(p);
    submitOnBehalf = submitOnBehalf == null ? java.util.List.of()
        : submitOnBehalf.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
  }

  /** Whether this caller may name a job's owner and project. */
  public boolean mayActFor(String caller) {
    return caller != null && submitOnBehalf.contains(caller);
  }

  public static FairnessProperties defaults() {
    return new FairnessProperties(true, 0, 0, Map.of(), java.util.List.of("admin"));
  }

  /** The limit for this project; 0 for none. */
  public int projectLimit(String project) {
    if (project == null) {
      return 0;
    }
    Integer named = projects.get(project);
    return named != null ? named : maxRunningPerProject;
  }
}
