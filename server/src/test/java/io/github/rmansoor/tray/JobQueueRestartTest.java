package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.jobs.JobService;
import io.github.rmansoor.tray.jobs.JobState;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** The queue is in Tray's database, so queued jobs survive a restart (CWDI-187). */
class JobQueueRestartTest {

  private static ConfigurableApplicationContext start(Path dir) {
    return start(dir, "--tray.sources.allowed.admin=file:/etl");
  }

  private static ConfigurableApplicationContext start(Path dir, String... more) {
    // Command-line arguments, not default properties: application.properties would override those.
    java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of(
        "--spring.datasource.url=jdbc:h2:file:" + dir.resolve("tray") + ";DB_CLOSE_ON_EXIT=FALSE",
        "--server.port=0",
        // CWDI-462: short test tokens, so evaluation mode on loopback
        "--tray.mode=evaluation", "--server.address=127.0.0.1",
        "--tray.reaper.enabled=false",
        "--tray.registration-token=restart-registration-token",
        "--tray.admin-token=restart-admin-token-0123"));
    args.addAll(java.util.List.of(more));
    return new SpringApplicationBuilder(TrayServerApplication.class).run(args.toArray(String[]::new));
  }

  /** With no tray.sources.allowed.* set, Tray runs repository objects but no local files. */
  @Test
  void withNothingSetRepositoryObjectsRunAndLocalFilesDont(@TempDir Path dir) {
    try (var tray = start(dir, new String[0])) { // no tray.sources.allowed.* at all
      JobService jobs = tray.getBean(JobService.class);
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> jobs.submit(new JobSubmission("trans",
          new JobSource("file", "/etl/x.ktr", null, null), null, null, null, null, null, null, null), "admin"))
          .isInstanceOf(io.github.rmansoor.tray.registry.ApiException.class)
          .hasMessageContaining("no local files");
      org.assertj.core.api.Assertions.assertThat(jobs.submit(new JobSubmission("trans",
          new JobSource("repository", "/public/x", "prod", null), null, null, null, null, null, null, null), "submitter")
          .job().jobId()).isNotBlank();
    }
  }

  @Test
  void queuedJobsSurviveARestart(@TempDir Path dir) {
    String keep;
    String cancelled;
    try (var tray = start(dir)) {
      JobService jobs = tray.getBean(JobService.class);
      keep = jobs.submit(new JobSubmission("job", new JobSource("file", "/etl/nightly.kjb", null, null), null,
          Map.of("RUN_DATE", "2026-12-10"), null, Map.of("region", "eu-west"), 8, null, null), "admin").job().jobId();
      cancelled = jobs.submit(new JobSubmission("trans", new JobSource("file", "/etl/x.ktr", null, null), null, null, null,
          null, null, null, null), "admin").job().jobId();
      jobs.cancel(cancelled, "admin");
    }

    try (var tray = start(dir)) {
      JobService jobs = tray.getBean(JobService.class);
      Job job = jobs.get(keep);
      assertThat(job.state()).isEqualTo(JobState.QUEUED);
      assertThat(job.priority()).isEqualTo(8);
      assertThat(job.parameterNames()).containsExactly("RUN_DATE");
      assertThat(job.requiredLabels()).containsEntry("region", "eu-west");
      assertThat(jobs.get(cancelled).state()).isEqualTo(JobState.CANCELLED);
      assertThat(jobs.list(List.of(JobState.QUEUED), 10)).extracting(Job::jobId).containsExactly(keep);
      assertThat(jobs.queueDepth()).isEqualTo(1);
    }
  }
}
