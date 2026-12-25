package io.github.rmansoor.tray.jobs;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.springframework.stereotype.Component;

/**
 * Runs Tray gave up on that a returning worker still has going while their job was sent again (CWDI-434). Found while
 * a heartbeat is stored; {@link JobSupervisor} asks the worker to stop them outside that transaction.
 */
@Component
public class StrayRuns {

  /** One run to stop: the worker that has it, and what Carte needs to find it. */
  public record Stray(String jobId, String workerId, String kind, String carteName, String carteId) {}

  private final ConcurrentLinkedQueue<Stray> queue = new ConcurrentLinkedQueue<>();

  void add(Stray stray) {
    if (!queue.contains(stray)) {
      queue.add(stray);
    }
  }

  List<Stray> drain() {
    List<Stray> out = new ArrayList<>();
    for (Stray s; (s = queue.poll()) != null; ) {
      out.add(s);
    }
    return out;
  }
}
