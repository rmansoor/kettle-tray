package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunDetails;
import io.github.rmansoor.tray.api.Dtos.RunEntry;
import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.api.Dtos.RunPart;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.runs.KeptLogs;
import io.github.rmansoor.tray.runs.KeptLogs.KeptPart;
import io.github.rmansoor.tray.runs.KeptLogs.Wanted;
import io.github.rmansoor.tray.runs.StreamedLogs;
import io.github.rmansoor.tray.runs.StreamedLogs.Streamed;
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
 * <p>
 * When the worker streamed the run's log (CWDI-651, {@link StreamedLogs}), the log is kept from the stream: whole, or
 * with only what the stream missed fetched from the worker, from the stream's last line on.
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
  /** How long a run's streamed log may take to end after the run did, and how often Tray looks (CWDI-651). */
  static final Duration STREAM_WAIT = Duration.ofSeconds(30);
  static final Duration STREAM_PAUSE = Duration.ofSeconds(3);

  private final KeptLogs kept;
  private final RunLogClient logs;
  private final RunDetailsClient details;
  private final StreamedLogs streams;
  private final WorkerRepository workers;

  LogFetcher(KeptLogs kept, RunLogClient logs, RunDetailsClient details, StreamedLogs streams,
      WorkerRepository workers) {
    this.workers = workers;
    this.kept = kept;
    this.logs = logs;
    this.details = details;
    this.streams = streams;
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
    if (streams != null && (streams.ending(w.workerId(), w.carteId()) || streamsLogs(w) && !streams.has(w.workerId(),
        w.carteId())) && kept.waitForStream(w, STREAM_PAUSE, STREAM_WAIT)) {
      return; // the run's end came before the end of its streamed log, or its first lines: those follow within seconds
    }
    Optional<Streamed> streamed = streams == null ? Optional.empty() : streams.peek(w.workerId(), w.carteId());
    try {
      LogText text = new LogText(kept.maxBytes());
      if (streamed.isPresent() && streamed.get().complete()) {
        text.add(streamed.get().text());
        kept.keep(w, text.toString(), parts(w), text.shortened(), false);
        streams.forget(w.workerId(), w.carteId());
        log.debug("kept the log of run {} on worker {} from the stream", w.carteId(), w.workerId());
        return;
      }
      RunLog end = logs.read(w.workerId(), w.carteId(), 0);
      if (end.running()) {
        kept.failed(w, "still_running", false);
        return;
      }
      boolean truncated = false;
      if (streamed.isPresent()) {
        text.add(streamed.get().text());
        truncated = fromLine(w, text, end, streamed.get().lastNr() + 1);
        log.debug("kept the log of run {} on worker {} from the stream and from line {} on the worker", w.carteId(),
            w.workerId(), streamed.get().lastNr() + 1);
      } else if (end.truncated()) {
        truncated = fromLine(w, text, end, 1);
      } else {
        text.add(end.text());
      }
      kept.keep(w, text.toString(), parts(w), text.shortened(), truncated);
      forget(w);
    } catch (ApiException e) {
      boolean last = FINAL.contains(e.code());
      if (last && streamed.isPresent()) {
        // the worker can't give the rest: keep what the stream has, said to be incomplete
        LogText text = new LogText(kept.maxBytes());
        text.add(streamed.get().text());
        kept.keep(w, text.toString(), List.of(), text.shortened(), true);
        forget(w);
        return;
      }
      kept.failed(w, e.code(), last);
      if (last) {
        forget(w);
      }
    } catch (RuntimeException e) {
      // Not its message: that could quote the log.
      log.error("couldn't keep the log of a run on worker {}: {}", w.workerId(), e.getClass().getSimpleName());
      kept.failed(w, "internal_error", false);
    }
  }

  /** Whether the run's worker streams the logs Tray keeps (CWDI-651). */
  private boolean streamsLogs(Wanted w) {
    return workers != null && workers.find(w.workerId()).map(r -> r.can(RegistryService.LOG_STREAM)).orElse(false);
  }

  private void forget(Wanted w) {
    if (streams != null) {
      streams.forget(w.workerId(), w.carteId());
    }
  }

  /**
   * Adds the log from a line on.
   *
   * @return true when the worker says that lines are missing, or may be
   */
  private boolean fromLine(Wanted w, LogText text, RunLog end, int first) {
    long stopAt = System.nanoTime() + TIME.toNanos();
    boolean truncated = false;
    int from = first;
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
