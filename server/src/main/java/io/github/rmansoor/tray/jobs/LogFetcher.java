package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunDetails;
import io.github.rmansoor.tray.api.Dtos.RunEntry;
import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.api.Dtos.RunPart;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.runs.KeptLogs;
import io.github.rmansoor.tray.runs.KeptLogs.KeptPart;
import io.github.rmansoor.tray.runs.KeptLogs.Wanted;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Fetches the log of an ended run from its worker so that Tray can keep it (CWDI-250), with its final figures and its
 * diagram. The calls are those of the page (CWDI-230, CWDI-247), under the same rules: signed, only to allowed
 * addresses, and over https unless http is allowed.
 */
@Component
public class LogFetcher {

  private static final Logger log = LoggerFactory.getLogger(LogFetcher.class);
  /** Asking again can't change these answers. */
  private static final Set<String> FINAL = Set.of("run_gone", "unknown_run", "run_log_unsupported");
  static final Duration TIME = Duration.ofMinutes(4);
  /** A job's sub-runs whose figures are kept. */
  static final int MAX_PARTS = 50;
  private static final int MAX_DEPTH = 20;

  private final KeptLogs kept;
  private final RunLogClient logs;
  private final RunDetailsClient details;

  LogFetcher(KeptLogs kept, RunLogClient logs, RunDetailsClient details) {
    this.kept = kept;
    this.logs = logs;
    this.details = details;
  }

  /** Fetches one log that is due; false when there is none. */
  public boolean fetchNext() {
    Optional<Wanted> next = kept.claimNext();
    next.ifPresent(this::fetch);
    return next.isPresent();
  }

  Optional<Wanted> claimNext() {
    return kept.claimNext();
  }

  void fetch(Wanted w) {
    try {
      RunLog end = logs.read(w.workerId(), w.carteId(), 0);
      if (end.running()) {
        kept.failed(w, "still_running", false);
        return;
      }
      LogText text = new LogText(kept.maxBytes());
      boolean truncated = false;
      if (end.truncated()) {
        truncated = fromTheStart(w, text, end);
      } else {
        text.add(end.text());
      }
      kept.keep(w, text.toString(), parts(w), text.shortened(), truncated);
    } catch (ApiException e) {
      kept.failed(w, e.code(), FINAL.contains(e.code()));
    } catch (RuntimeException e) {
      // Not its message: that could quote the log.
      log.error("couldn't keep the log of a run on worker {}: {}", w.workerId(), e.getClass().getSimpleName());
      kept.failed(w, "internal_error", false);
    }
  }

  /** True when the worker says that lines are missing, or may be. */
  private boolean fromTheStart(Wanted w, LogText text, RunLog end) {
    long stopAt = System.nanoTime() + TIME.toNanos();
    boolean truncated = false;
    int from = 1;
    while (true) {
      RunLog page = logs.read(w.workerId(), w.carteId(), from);
      text.add(page.text());
      truncated |= page.truncated();
      if (!page.more() || page.nextLine() <= from) {
        return truncated;
      }
      from = page.nextLine();
      if (System.nanoTime() > stopAt) {
        text.skip();
        text.add(end.text());
        return true;
      }
    }
  }

  /** The run and, for a job, what its entries ran. Without them the log is still worth keeping. */
  private List<KeptPart> parts(Wanted w) {
    List<KeptPart> found = new ArrayList<>();
    Deque<List<RunPart>> open = new ArrayDeque<>(List.of(List.of()));
    long stopAt = System.nanoTime() + TIME.toNanos();
    while (!open.isEmpty() && found.size() < MAX_PARTS && System.nanoTime() < stopAt) {
      List<RunPart> path = open.removeFirst();
      RunDetails d;
      try {
        d = details.read(w.workerId(), w.carteId(), path, null);
      } catch (ApiException e) {
        if (path.isEmpty()) {
          return found;
        }
        continue;
      }
      found.add(new KeptPart(path, d));
      if (d.entries() != null && path.size() < MAX_DEPTH) {
        for (RunEntry e : d.entries()) {
          if (e.opens()) {
            List<RunPart> next = new ArrayList<>(path);
            next.add(new RunPart(e.name(), e.copy()));
            open.addLast(List.copyOf(next));
          }
        }
      }
    }
    return found;
  }
}
