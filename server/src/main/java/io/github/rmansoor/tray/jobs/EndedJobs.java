package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.TrayProperties;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes ended jobs after {@code tray.runs.retention-days}, like the run history, and drops the parameter and variable
 * values of ended jobs that still have them. A job loses its values in the step that ends it, so this is for jobs that
 * ended under an older Tray.
 */
@Component
public class EndedJobs {

  private static final Logger log = LoggerFactory.getLogger(EndedJobs.class);

  private final JobRepository jobs;
  private final TrayProperties props;
  private final Clock clock;
  private final boolean scheduled;
  private final AtomicBoolean busy = new AtomicBoolean();
  private volatile boolean stopping;

  public EndedJobs(JobRepository jobs, TrayProperties props, Clock clock,
      @Value("${tray.reaper.enabled:true}") boolean scheduled) {
    this.jobs = jobs;
    this.props = props;
    this.clock = clock;
    this.scheduled = scheduled;
  }

  /** At start-up and every hour, on a thread of its own: the first time may take minutes, and dispatching can't wait. */
  @Scheduled(fixedDelayString = "1h", initialDelayString = "5s")
  void tick() {
    if (scheduled && busy.compareAndSet(false, true)) {
      Thread.ofVirtual().name("ended-jobs").start(() -> {
        try {
          cleanUp();
        } catch (RuntimeException e) {
          log.error("cleaning up ended jobs failed; Tray tries again in an hour", e);
        } finally {
          busy.set(false);
        }
      });
    }
  }

  @PreDestroy
  void stop() {
    stopping = true;
  }

  /** In small steps, so it can stop at any point and go on later. */
  public void cleanUp() {
    int deleted = 0;
    for (int n = JobRepository.BATCH; n == JobRepository.BATCH && !stopping; deleted += n) {
      n = jobs.deleteEndedBefore(clock.instant().minus(props.runs().retention()));
    }
    if (deleted > 0) {
      log.info("deleted {} jobs that ended more than {} days ago", deleted, props.runs().retentionDays());
    }
    for (String at = ""; at != null && !stopping;) {
      at = jobs.dropLeftValues(at);
    }
  }
}
