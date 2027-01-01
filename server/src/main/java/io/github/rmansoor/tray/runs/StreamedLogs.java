package io.github.rmansoor.tray.runs;

import io.github.rmansoor.tray.events.RunEvent;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The logs of running runs as their workers stream them (CWDI-651), so that Tray can keep an ended run's log without
 * fetching it from the worker, or fetch only what the stream missed.
 * <p>
 * For a run whose log Tray keeps, the worker sends each line of the run's log as a {@code logline} event: the line as
 * the run's log file has it ({@code text}), its number in the worker's log buffer ({@code nr}) and the number of the
 * run's line before it in the stream ({@code prev}, 0 for the first). Lines come in number order. The run's
 * {@code end} event says the number of the run's last line ({@code lastLine}) and, when the worker stopped streaming
 * (its queue was full, or a line came too late), the first line it left out ({@code gapFrom}).
 * <ul>
 *   <li>A line whose {@code prev} isn't the last line Tray has means lines were lost on the way (a push failed, or
 *       Tray restarted): Tray appends no more, and fetches the rest from the worker from its last line on.</li>
 *   <li>Tray holds at most {@link #MAX_RUN} of one run and {@link #MAX_TOTAL} of all, in memory only. A run past
 *       either needs the whole fetch, as before; so does a run streamed while Tray restarted.</li>
 *   <li>A line longer than {@link #MAX_LINE} is cut there and ends with {@link #CUT}; the worker's file keeps it
 *       whole.</li>
 * </ul>
 */
@Component
public class StreamedLogs {

  static final int MAX_RUN = 5 * 1024 * 1024;
  static final long MAX_TOTAL = 256L * 1024 * 1024;
  public static final int MAX_LINE = 16 * 1024;
  public static final String CUT = " [line truncated]";
  /** A stream nobody took this long after its last event is dropped. */
  static final Duration TTL = Duration.ofHours(2);

  /**
   * What the stream holds of an ended run's log.
   *
   * @param text     its lines up to {@code lastNr}, each ending with a line break
   * @param lastNr   the number of its last line; the rest of the log starts after it (0: from the start)
   * @param complete the whole log: nothing needs fetching
   */
  public record Streamed(String text, int lastNr, boolean complete) {}

  private static final class Stream {
    private StringBuilder text = new StringBuilder();
    private int[] nrs = new int[64];
    private int[] ends = new int[64];
    private int lines;
    private long bytes;
    private int lastNr;
    private boolean broken;
    private boolean full;
    private boolean ended;
    private Integer lastLine;
    private Integer gapFrom;
    private Instant touched;
  }

  private final LogVault vault;
  private final Clock clock;
  private final Map<String, Stream> streams = new ConcurrentHashMap<>();
  private final AtomicLong total = new AtomicLong();

  StreamedLogs(LogVault vault, Clock clock) {
    this.vault = vault;
    this.clock = clock;
  }

  /** Whether Tray keeps run logs now, so workers should stream them. */
  public boolean wanted() {
    return vault.problem() == null;
  }

  /** Takes the {@code logline} events of a push, and the {@code lastLine} and {@code gapFrom} of its end event. */
  public void accept(String workerId, String carteId, List<RunEvent> events) {
    if (!wanted()) {
      return;
    }
    Stream s = null;
    for (RunEvent e : events) {
      boolean line = "logline".equals(e.kind());
      if (!line && !"end".equals(e.kind())) {
        continue;
      }
      if (s == null) {
        if (!line && (e.data() == null || !e.data().containsKey("lastLine"))) {
          s = streams.get(key(workerId, carteId)); // the end of a run that streams no lines
          if (s == null) {
            continue;
          }
        } else {
          s = streams.computeIfAbsent(key(workerId, carteId), k -> new Stream());
        }
      }
      synchronized (s) {
        s.touched = clock.instant();
        Map<String, Object> data = e.data() == null ? Map.of() : e.data();
        if (line) {
          line(s, data);
        } else {
          s.ended = true;
          s.lastLine = number(data.get("lastLine"));
          s.gapFrom = number(data.get("gapFrom"));
        }
      }
    }
  }

  private void line(Stream s, Map<String, Object> data) {
    Integer nr = number(data.get("nr"));
    Integer prev = number(data.get("prev"));
    Object text = data.get("text");
    if (s.broken || s.full || s.ended) {
      return;
    }
    if (nr == null || prev == null || !(text instanceof String t) || nr <= prev || prev != s.lastNr) {
      s.broken = true; // lost on the way: the rest comes from the worker
      return;
    }
    t = cut(t);
    long size = t.getBytes(StandardCharsets.UTF_8).length + 1L;
    if (s.bytes + size > MAX_RUN || total.addAndGet(size) > MAX_TOTAL) {
      if (s.bytes + size <= MAX_RUN) {
        total.addAndGet(-size);
      }
      overflow(s);
      return;
    }
    s.text.append(t).append('\n');
    s.bytes += size;
    if (s.lines == s.nrs.length) {
      s.nrs = Arrays.copyOf(s.nrs, s.lines * 2);
      s.ends = Arrays.copyOf(s.ends, s.lines * 2);
    }
    s.nrs[s.lines] = nr;
    s.ends[s.lines] = s.text.length();
    s.lines++;
    s.lastNr = nr;
  }

  /** Past a cap: the whole log will be fetched; free what is held. */
  private void overflow(Stream s) {
    s.full = true;
    total.addAndGet(-s.bytes);
    s.bytes = 0;
    s.text = null;
    s.nrs = new int[0];
    s.ends = new int[0];
    s.lines = 0;
  }

  /** A line longer than {@link #MAX_LINE} bytes, cut there with {@link #CUT}. */
  public static String cut(String line) {
    byte[] b = line.getBytes(StandardCharsets.UTF_8);
    if (b.length <= MAX_LINE) {
      return line;
    }
    int keep = MAX_LINE - CUT.getBytes(StandardCharsets.UTF_8).length;
    String head = new String(b, 0, keep, StandardCharsets.UTF_8);
    // a character cut in half decodes as U+FFFD: leave it out
    if (head.endsWith("\uFFFD") && !line.startsWith(head)) {
      head = head.substring(0, head.length() - 1);
    }
    return head + CUT;
  }

  /**
   * What the stream holds of an ended run's log, if it can be used: empty when it has nothing from the log's start
   * (or went over a cap), so the whole log is fetched.
   */
  public Optional<Streamed> peek(String workerId, String carteId) {
    Stream s = streams.get(key(workerId, carteId));
    if (s == null) {
      return Optional.empty();
    }
    synchronized (s) {
      if (s.full) {
        return Optional.empty();
      }
      int n = s.lines;
      if (s.gapFrom != null) {
        while (n > 0 && s.nrs[n - 1] >= s.gapFrom) {
          n--;
        }
      }
      int lastNr = n == 0 ? 0 : s.nrs[n - 1];
      boolean complete = s.ended && !s.broken && s.gapFrom == null && s.lastLine != null && s.lastLine == s.lastNr;
      if (!complete && n == 0) {
        return Optional.empty();
      }
      return Optional.of(new Streamed(s.text.substring(0, n == 0 ? 0 : s.ends[n - 1]), lastNr, complete));
    }
  }

  /**
   * Whether the worker is streaming the run's log and hasn't sent its end yet, while nothing went wrong with it: the
   * kept log is then best taken a few seconds later.
   */
  public boolean ending(String workerId, String carteId) {
    Stream s = streams.get(key(workerId, carteId));
    if (s == null) {
      return false;
    }
    synchronized (s) {
      return !s.ended && !s.full && !s.broken;
    }
  }

  /** Whether any of the run's log came in a stream. */
  public boolean has(String workerId, String carteId) {
    return streams.containsKey(key(workerId, carteId));
  }

  /** The run's log is kept, or won't be: drop its stream. */
  public void forget(String workerId, String carteId) {
    Stream s = streams.remove(key(workerId, carteId));
    if (s != null) {
      synchronized (s) {
        total.addAndGet(-s.bytes);
        s.bytes = 0;
      }
    }
  }

  @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT10M")
  public void dropStale() {
    Instant before = clock.instant().minus(TTL);
    streams.forEach((k, s) -> {
      boolean stale;
      synchronized (s) {
        stale = s.touched.isBefore(before);
      }
      if (stale) {
        int bar = k.indexOf('\n');
        forget(k.substring(0, bar), k.substring(bar + 1));
      }
    });
  }

  int size() {
    return streams.size();
  }

  long heldBytes() {
    return total.get();
  }

  private static String key(String workerId, String carteId) {
    return workerId + "\n" + carteId;
  }

  private static Integer number(Object o) {
    if (o instanceof Number n && n.longValue() >= 0 && n.longValue() <= Integer.MAX_VALUE) {
      return n.intValue();
    }
    return null;
  }
}
