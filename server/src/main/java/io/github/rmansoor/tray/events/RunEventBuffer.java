package io.github.rmansoor.tray.events;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Per-run, in-memory event buffer for CWDI-209. Workers push batches; subscribers read from a sequence number and
 * long-poll until new events arrive or the run ends.
 *
 * <p>Each run buffer holds at most {@link #MAX_EVENTS} events. When it fills, the oldest non-final events are dropped
 * and a synthetic {@code error} event is inserted so subscribers know they missed something. Buffers are cleared
 * {@link #TTL} after the run ends (a final {@code end} event is appended).
 *
 * <p>Thread-safe: multiple workers can push (though only one should per run) and multiple subscribers can poll.
 */
@Component
public class RunEventBuffer {

  private static final Logger log = LoggerFactory.getLogger(RunEventBuffer.class);

  static final int MAX_EVENTS = 2_000;
  /** How long to keep a finished run's buffer before discarding it (lets late subscribers drain). */
  static final Duration TTL = Duration.ofMinutes(10);

  /** Maximum events returned in one poll response. */
  static final int MAX_POLL = 500;
  /** Long-poll wait timeout. */
  static final Duration POLL_TIMEOUT = Duration.ofSeconds(30);

  /**
   * One run's buffer. Guards both the event list and the done/expiry state with a single lock so that
   * "append + signal" and "read + wait" are atomic w.r.t. each other.
   */
  static final class Buffer {
    final String runId;
    /** Who submitted the job, for access control ("submitting principal"). Null for runs not submitted via Tray. */
    final String submittedBy;
    final ReentrantLock lock = new ReentrantLock();
    final Condition notEmpty = lock.newCondition();
    final List<RunEvent> events = new ArrayList<>();
    final AtomicLong nextSeq = new AtomicLong(0);
    volatile boolean ended = false;
    volatile Instant endedAt = null;

    Buffer(String runId, String submittedBy) {
      this.runId = runId;
      this.submittedBy = submittedBy;
    }
  }

  /** runId → buffer */
  final ConcurrentHashMap<String, Buffer> buffers = new ConcurrentHashMap<>();

  /**
   * Records that a job was submitted so its run events can be matched to a principal. Called by
   * {@link io.github.rmansoor.tray.jobs.JobService} when a job is submitted.
   */
  public void register(String trayJobId, String submittedBy) {
    buffers.computeIfAbsent(trayJobId, id -> new Buffer(id, submittedBy));
  }

  /**
   * Appends events pushed from a worker. {@code runId} is the Tray job id. Returns the count of events actually
   * stored (invalid kinds such as {@code rows} are dropped).
   */
  public int push(String runId, List<RunEvent> incoming) {
    Buffer buf = buffers.computeIfAbsent(runId, id -> new Buffer(id, null));
    buf.lock.lock();
    try {
      if (buf.ended) {
        return 0;
      }
      int stored = 0;
      for (RunEvent raw : incoming) {
        if (!RunEvent.VALID_KINDS.contains(raw.kind())) {
          continue; // skip rows or unknown kinds
        }
        // Evict oldest non-end events when full.
        if (buf.events.size() >= MAX_EVENTS) {
          evict(buf);
        }
        long seq = buf.nextSeq.getAndIncrement();
        RunEvent ev = new RunEvent(seq, runId, raw.at(), raw.kind(), raw.source(), raw.data());
        buf.events.add(ev);
        stored++;
        if ("end".equals(ev.kind())) {
          buf.ended = true;
          buf.endedAt = Instant.now();
        }
      }
      if (stored > 0) {
        buf.notEmpty.signalAll();
      }
      return stored;
    } finally {
      buf.lock.unlock();
    }
  }

  /**
   * Finalises a run buffer with a synthetic {@code end} event carrying the given state. Called when Tray's
   * {@link io.github.rmansoor.tray.jobs.JobTracker} moves the job to a terminal state and the worker never sent an
   * end event (e.g. the worker went offline). {@code state} is a {@code RunState} wire name.
   */
  public void finalise(String runId, String state) {
    Buffer buf = buffers.get(runId);
    if (buf == null || buf.ended) {
      return;
    }
    Map<String, Object> data = Map.of("state", state, "synthetic", true);
    push(runId, List.of(new RunEvent(0, runId, System.currentTimeMillis(), "end", null, data)));
  }

  /**
   * Returns events with seq ≥ {@code fromSeq}, up to {@link #MAX_POLL}. Blocks up to {@link #POLL_TIMEOUT} when
   * there are none yet (long-poll). Returns an empty list when the run is unknown.
   */
  public List<RunEvent> poll(String runId, long fromSeq) throws InterruptedException {
    Buffer buf = buffers.get(runId);
    if (buf == null) {
      return List.of();
    }
    long deadlineNanos = System.nanoTime() + POLL_TIMEOUT.toNanos();
    buf.lock.lockInterruptibly();
    try {
      while (true) {
        List<RunEvent> slice = slice(buf, fromSeq);
        if (!slice.isEmpty() || buf.ended) {
          return slice;
        }
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return List.of();
        }
        buf.notEmpty.awaitNanos(remaining);
      }
    } finally {
      buf.lock.unlock();
    }
  }

  /** Whether the run's buffer exists and has ended (all events have been delivered). */
  public boolean isEnded(String runId) {
    Buffer buf = buffers.get(runId);
    return buf != null && buf.ended;
  }

  /** The submitting principal for access-control checks; null when the run isn't registered or was submitted directly. */
  public String submittedBy(String runId) {
    Buffer buf = buffers.get(runId);
    return buf == null ? null : buf.submittedBy;
  }

  /**
   * Removes buffers whose run ended more than {@link #TTL} ago. Called periodically by
   * {@link io.github.rmansoor.tray.registry.ReaperScheduler} (or in tests directly).
   */
  public void evictExpired(Instant now) {
    buffers.entrySet().removeIf(e -> {
      Buffer buf = e.getValue();
      return buf.ended && buf.endedAt != null && buf.endedAt.plus(TTL).isBefore(now);
    });
  }

  /** Number of live buffers; for monitoring. */
  public int size() {
    return buffers.size();
  }

  // ------------------------------------------------- internals

  private static List<RunEvent> slice(Buffer buf, long fromSeq) {
    List<RunEvent> out = new ArrayList<>();
    for (RunEvent ev : buf.events) {
      if (ev.seq() >= fromSeq) {
        out.add(ev);
        if (out.size() >= MAX_POLL) {
          break;
        }
      }
    }
    return out;
  }

  /** Drops the oldest quarter of non-end events and inserts a gap notice. */
  private void evict(Buffer buf) {
    int drop = MAX_EVENTS / 4;
    int removed = 0;
    var it = buf.events.iterator();
    while (it.hasNext() && removed < drop) {
      RunEvent ev = it.next();
      if (!"end".equals(ev.kind())) {
        it.remove();
        removed++;
      }
    }
    if (removed > 0) {
      long seq = buf.nextSeq.getAndIncrement();
      buf.events.add(0, new RunEvent(seq, buf.runId, System.currentTimeMillis(), "error", null,
          Map.of("message", removed + " events dropped: buffer full")));
      log.warn("run {}: dropped {} events (buffer full)", buf.runId, removed);
    }
  }
}
