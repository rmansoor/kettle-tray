package io.github.rmansoor.tray.events;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The live events of runs Tray dispatched (CWDI-209), one bounded buffer per run, in this Tray's memory. Workers push
 * batches; subscribers read from a sequence number and wait until more arrive or the run ends. Nothing is persisted:
 * the run store keeps status and history, and these events are only for following a run live.
 *
 * <ul>
 *   <li><b>Sequence numbers</b> are unique and increasing within a run, and they keep increasing across a Tray
 *       restart: each buffer starts at its creation time in milliseconds times 1000. So a subscriber that resumes with
 *       the last sequence it saw gets every event Tray still has after it, never an older one.</li>
 *   <li><b>Bounds.</b> A buffer keeps the newest {@link #MAX_EVENTS}. A reader that asks for events that were dropped
 *       gets an {@code error} event saying how many, just before the oldest one kept.</li>
 *   <li><b>End.</b> A run's stream ends with one {@code end} event: the worker's own, or one Tray adds when it sees
 *       the run end some other way ({@link #finalise}: lost, cancelled, timed out, or ended in a heartbeat first).
 *       Nothing is added after it. A buffer is dropped {@link #TTL} after its end.</li>
 * </ul>
 */
@Component
public class RunEventBuffer {

  private static final Logger log = LoggerFactory.getLogger(RunEventBuffer.class);

  static final int MAX_EVENTS = 2_000;
  /** How long a run's events are kept after it ends, for subscribers that catch up late. */
  static final Duration TTL = Duration.ofMinutes(10);
  /** At most this many events in one read. */
  static final int MAX_READ = 500;

  /** One read: the events from the requested sequence on, and whether the stream has ended after them. */
  public record Slice(List<RunEvent> events, boolean ended) {}

  static final class Buffer {
    final String runId;
    final ReentrantLock lock = new ReentrantLock();
    final Condition changed = lock.newCondition();
    final List<RunEvent> events = new ArrayList<>();
    long nextSeq;
    long dropped;
    boolean ended;
    Instant endedAt;

    Buffer(String runId, long firstSeq) {
      this.runId = runId;
      this.nextSeq = firstSeq;
    }
  }

  private final Clock clock;
  /** runId (the Tray job id) -> its buffer. */
  final ConcurrentHashMap<String, Buffer> buffers = new ConcurrentHashMap<>();

  @Autowired
  public RunEventBuffer(Clock clock) {
    this.clock = clock;
  }

  RunEventBuffer() {
    this(Clock.systemUTC());
  }

  /** Stores events a worker pushed, in order. Kinds other than status, metrics, log, error and end are dropped. */
  public int push(String runId, List<RunEvent> incoming) {
    Buffer buf = buffer(runId);
    buf.lock.lock();
    try {
      int stored = 0;
      for (RunEvent e : incoming) {
        if (buf.ended) {
          break;
        }
        if (RunEvent.VALID_KINDS.contains(e.kind())) {
          append(buf, e.at(), e.kind(), e.source(), e.data());
          stored++;
        }
      }
      if (stored > 0) {
        buf.changed.signalAll();
      }
      return stored;
    } finally {
      buf.lock.unlock();
    }
  }

  /**
   * Ends a run's stream with an {@code end} event Tray adds ({@code synthetic: true}), unless it has ended already.
   * {@code state} is one of finished, failed, stopped, lost, cancelled.
   */
  public void finalise(String runId, String state, String reason) {
    finalise(runId, state, reason, null);
  }

  /** @param code the reason as a code ({@link io.github.rmansoor.tray.runs.LostReason}), or null */
  public void finalise(String runId, String state, String reason, String code) {
    Buffer buf = buffer(runId);
    buf.lock.lock();
    try {
      if (buf.ended) {
        return;
      }
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("state", state);
      data.put("synthetic", true);
      if (reason != null && !reason.isBlank()) {
        data.put("reason", reason);
      }
      if (code != null) {
        data.put("code", code);
      }
      append(buf, clock.millis(), "end", Map.of("type", "run"), data);
      buf.changed.signalAll();
    } finally {
      buf.lock.unlock();
    }
  }

  /**
   * The run's worker was lost and Tray queued the job again: a {@code status} event says so, and the stream stays open
   * for the next attempt, whose events follow under the same run id.
   */
  public void requeued(String runId, String reason, String code) {
    Buffer buf = buffers.get(runId);
    if (buf == null) {
      return;
    }
    buf.lock.lock();
    try {
      if (!buf.ended) {
        append(buf, clock.millis(), "status", Map.of("type", "run"), 
            Map.of("state", "requeued", "reason", reason, "code", code));
        buf.changed.signalAll();
      }
    } finally {
      buf.lock.unlock();
    }
  }

  /** Makes sure a run that hasn't ended has a buffer, so a subscriber can wait for its first events. */
  public void open(String runId) {
    buffer(runId);
  }

  /** Whether Tray holds events for this run at all. */
  public boolean has(String runId) {
    return buffers.containsKey(runId);
  }

  /**
   * The events with {@code seq >= fromSeq}, at most {@link #MAX_READ}. When there are none yet and the stream hasn't
   * ended, waits up to {@code wait} for more. An unknown run reads as empty and not ended, at once.
   */
  public Slice read(String runId, long fromSeq, Duration wait) throws InterruptedException {
    Buffer buf = buffers.get(runId);
    if (buf == null) {
      return new Slice(List.of(), false);
    }
    long deadline = System.nanoTime() + wait.toNanos();
    buf.lock.lockInterruptibly();
    try {
      while (true) {
        List<RunEvent> slice = slice(buf, fromSeq);
        if (!slice.isEmpty() || buf.ended) {
          boolean last = buf.ended && (slice.isEmpty() || slice.get(slice.size() - 1).seq() == buf.nextSeq - 1);
          return new Slice(slice, last);
        }
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return new Slice(List.of(), false);
        }
        buf.changed.awaitNanos(left);
      }
    } finally {
      buf.lock.unlock();
    }
  }

  /** Drops the buffers of runs that ended more than {@link #TTL} ago. Called by the Reaper. */
  public void evictExpired(Instant now) {
    buffers.values().removeIf(b -> {
      b.lock.lock();
      try {
        return b.ended && b.endedAt != null && b.endedAt.plus(TTL).isBefore(now);
      } finally {
        b.lock.unlock();
      }
    });
  }

  public int size() {
    return buffers.size();
  }

  // ------------------------------------------------------------------ internals

  private Buffer buffer(String runId) {
    return buffers.computeIfAbsent(runId, id -> new Buffer(id, TimeUnit.MILLISECONDS.toMicros(clock.millis())));
  }

  /** Under the buffer's lock. */
  private void append(Buffer buf, long at, String kind, Map<String, Object> source, Map<String, Object> data) {
    if (buf.events.size() >= MAX_EVENTS) {
      int drop = MAX_EVENTS / 4;
      buf.events.subList(0, drop).clear();
      buf.dropped += drop;
      log.warn("run {}: dropped the oldest {} events (buffer full)", buf.runId, drop);
    }
    RunEvent e = new RunEvent(buf.nextSeq++, buf.runId, at, kind, source, data);
    buf.events.add(e);
    if ("end".equals(kind)) {
      buf.ended = true;
      buf.endedAt = clock.instant();
    }
  }

  /** Under the buffer's lock. Adds the notice of dropped events when the reader asked for some of them. */
  private static List<RunEvent> slice(Buffer buf, long fromSeq) {
    List<RunEvent> out = new ArrayList<>();
    if (buf.dropped > 0 && !buf.events.isEmpty()) {
      long oldest = buf.events.get(0).seq();
      if (fromSeq < oldest) {
        out.add(new RunEvent(oldest - 1, buf.runId, buf.events.get(0).at(), "error", Map.of("type", "run"),
            Map.of("message", buf.dropped + " earlier events were dropped: Tray keeps the newest " + MAX_EVENTS + " of a run",
                "dropped", buf.dropped)));
      }
    }
    for (RunEvent e : buf.events) {
      if (out.size() >= MAX_READ) {
        break;
      }
      if (e.seq() >= fromSeq) {
        out.add(e);
      }
    }
    return out;
  }
}
