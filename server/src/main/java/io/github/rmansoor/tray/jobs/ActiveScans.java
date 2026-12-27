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

  /** One scan on a worker; {@code server} only for a scan run of the Pentaho Server (CWDI-513). */
  public record Scan(String workerId, String owner, String project, ServerScan server) {
    public Scan(String workerId, String owner, String project) {
      this(workerId, owner, project, null);
    }
  }

  /**
   * A scan run of the Pentaho Server (CWDI-513): the server's run id, who submitted it, and what Tray tells that
   * server about it at {@code GET /jobs/by-run/{runId}} while the rows flow, so the server can answer the worker's claim
   * as for any of its runs.
   */
  public record ServerScan(String submitter, String runId, io.github.rmansoor.tray.api.Dtos.Job job) {}

  /** Removes the scan when closed; closing twice is harmless. */
  public interface Handle extends AutoCloseable {
    @Override
    void close();
  }

  private final Map<Object, Scan> running = new ConcurrentHashMap<>();
  private final AtomicInteger waiting = new AtomicInteger();

  /** A scan starts on this worker. */
  public Handle started(String workerId, String owner, String project) {
    return started(workerId, owner, project, null);
  }

  /** A scan starts on this worker; a scan run of the Pentaho Server when {@code server} isn't null. */
  public Handle started(String workerId, String owner, String project, ServerScan server) {
    Object key = new Object();
    running.put(key, new Scan(Objects.requireNonNull(workerId), owner, project, server));
    return () -> running.remove(key);
  }

  /** The submitter's scan run with this run id while its rows flow; empty before and after. */
  public java.util.Optional<ServerScan> serverScan(String submitter, String runId) {
    return running.values().stream().map(Scan::server).filter(Objects::nonNull)
        .filter(s -> s.submitter().equals(submitter) && s.runId().equals(runId)).findFirst();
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
