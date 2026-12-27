package io.github.rmansoor.tray.jobs;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * The data service scans Tray is relaying now (CWDI-492). A scan is the pipeline behind a data service, run on a
 * worker for one SQL query. It isn't a job: nothing is queued or kept, so it lives only here, while its rows flow.
 *
 * <p>Scans still share the workers fairly with jobs (design 6.5): each takes a slot on its worker ({@link
 * io.github.rmansoor.tray.jobs.placement.PlacementService#loads}), counts for its owner and project in fair sharing
 * ({@link Dispatcher#overLimit}), and has interactive priority: while a scan waits for a slot, no batch job is
 * started ({@link Dispatcher}).
 */
@Component
public class ActiveScans {

  /** One scan on a worker. */
  public record Scan(String workerId, String owner, String project) {}

  /** Removes the scan when closed; closing twice is harmless. */
  public interface Handle extends AutoCloseable {
    @Override
    void close();
  }

  private final Map<Object, Scan> running = new ConcurrentHashMap<>();
  private final AtomicInteger waiting = new AtomicInteger();

  /** A scan starts on this worker. */
  public Handle started(String workerId, String owner, String project) {
    Object key = new Object();
    running.put(key, new Scan(Objects.requireNonNull(workerId), owner, project));
    return () -> running.remove(key);
  }

  /** A scan waits for a slot; close the handle once it has one or gives up. */
  public Handle waiting() {
    waiting.incrementAndGet();
    java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
    return () -> {
      if (done.compareAndSet(false, true)) {
        waiting.decrementAndGet();
      }
    };
  }

  /** Scans waiting for a slot now. */
  public int waitingNow() {
    return waiting.get();
  }

  public int onWorker(String workerId) {
    return (int) running.values().stream().filter(s -> s.workerId().equals(workerId)).count();
  }

  public int ofOwner(String owner) {
    return owner == null ? 0 : (int) running.values().stream().filter(s -> owner.equals(s.owner())).count();
  }

  public int ofProject(String project) {
    return project == null ? 0 : (int) running.values().stream().filter(s -> project.equals(s.project())).count();
  }

  public int size() {
    return running.size();
  }
}
