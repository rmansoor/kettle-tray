package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.jobs.JobRepository;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.JobService;
import io.github.rmansoor.tray.jobs.JobState;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** Fair sharing (CWDI-334), against the real schema: queue order between owners, and per-owner and per-project limits. */
@TestPropertySource(properties = {
    "tray.fairness.max-running-per-owner=2",
    "tray.fairness.max-running-per-project=0",
    "tray.fairness.projects.finance=1",
    "tray.fairness.submit-on-behalf=admin,pentaho"})
class FairSharingTest extends ApiTestSupport {

  @Autowired JobService jobs;
  @Autowired JobRepository repo;
  @Autowired Dispatcher dispatcher;

  private String submit(String name, String owner, String project, Integer priority) {
    return submitAs("pentaho", name, owner, project, priority);
  }

  private String submitAs(String caller, String name, String owner, String project, Integer priority) {
    return jobs.submit(new JobSubmission("trans", new JobSource("file", "/etl/" + name + ".ktr", null), name, null, null,
        null, priority, null, null, null, owner, project), caller).job().jobId();
  }

  private void running(String jobId) {
    jdbc.sql("UPDATE tray_job SET state = 'RUNNING', worker_id = 'w1' WHERE job_id = ?").param(jobId).update();
  }

  private List<String> queueOrder() {
    return repo.findQueued(100).stream().map(JobRow::name).toList();
  }

  @Test
  void ownersTakeTurnsWithinOnePriority() {
    for (int i = 1; i <= 4; i++) {
      submit("alice-" + i, "alice", null, null);
    }
    submit("bob-1", "bob", null, null);
    submit("bob-2", "bob", null, null);
    submit("carol-1", "carol", null, null);
    assertThat(queueOrder()).containsExactly("alice-1", "bob-1", "carol-1", "alice-2", "bob-2", "alice-3", "alice-4");
    // The job list shows the same order, and whom each job counts for.
    List<Job> listed = jobs.list(List.of(JobState.QUEUED), 100).stream().toList();
    assertThat(listed).extracting(Job::name).startsWith("alice-1", "bob-1", "carol-1");
    assertThat(listed.get(0).owner()).isEqualTo("alice");
  }

  @Test
  void anOwnerAlreadyRunningJobsWaitsBehindOthers() {
    running(submit("alice-running-1", "alice", null, null));
    submit("alice-1", "alice", null, null);
    submit("bob-1", "bob", null, null);
    assertThat(queueOrder()).containsExactly("bob-1", "alice-1");
  }

  @Test
  void priorityStillComesFirst() {
    submit("bob-1", "bob", null, null);
    submit("alice-urgent", "alice", null, 9);
    submit("alice-2", "alice", null, 9);
    assertThat(queueOrder()).containsExactly("alice-urgent", "alice-2", "bob-1");
  }

  @Test
  void withoutAnOwnerAJobCountsAsItsSubmitters() {
    String id = submit("plain", null, null, null);
    assertThat(jobs.get(id).owner()).isEqualTo("pentaho");
    assertThat(jobs.get(id).project()).isNull();
  }

  @Test
  void anOwnerAtTheLimitWaitsAndSaysWhy() {
    running(submit("alice-a", "alice", null, null));
    running(submit("alice-b", "alice", null, null));
    String third = submit("alice-c", "alice", null, null);
    String bobs = submit("bob-1", "bob", null, null);
    dispatcher.dispatchOnce(); // no workers: nothing starts, but each job says what it waits for
    assertThat(jobs.get(third).state()).isEqualTo(JobState.QUEUED);
    assertThat(jobs.get(third).placement()).contains("alice has 2 jobs running").contains("(2)");
    assertThat(jobs.get(third).waitingCode()).as("CWDI-328").isEqualTo("held_fair_share");
    assertThat(jobs.get(bobs).placement()).doesNotContain("jobs running");
  }

  @Test
  void aProjectAtItsOwnLimitWaitsAndOthersDont() {
    running(submit("fin-a", "alice", "finance", null));
    String fin = submit("fin-b", "bob", "finance", null);
    String ops = submit("ops-a", "bob", "ops", null);
    dispatcher.dispatchOnce();
    assertThat(jobs.get(fin).placement()).contains("project finance has 1 jobs running");
    assertThat(jobs.get(ops).placement()).doesNotContain("jobs running");
    assertThat(jobs.get(fin).project()).isEqualTo("finance");
  }

  /** A preview of the Pentaho Server's designer (CWDI-329); set here directly, as only a server source may ask for it. */
  private void preview(String jobId) {
    jdbc.sql("UPDATE tray_job SET preview = TRUE WHERE job_id = ?").param(jobId).update();
  }

  @Test
  void previewsGoFirstWhateverTheirPriorityOrOwner() {
    submit("bob-urgent", "bob", null, 9);
    submit("alice-1", "alice", null, null);
    preview(submit("alice-preview", "alice", null, null));
    assertThat(queueOrder()).containsExactly("alice-preview", "bob-urgent", "alice-1");
  }

  @Test
  void fairSharingDoesntHoldBackAPreview() {
    running(submit("alice-a", "alice", null, null));
    running(submit("alice-b", "alice", null, null));
    String load = submit("alice-load", "alice", null, null);
    String look = submit("alice-look", "alice", null, null);
    preview(look);
    dispatcher.dispatchOnce();
    assertThat(jobs.get(load).waitingCode()).isEqualTo("held_fair_share");
    assertThat(jobs.get(look).waitingCode()).as("no worker here, but not held back").isEqualTo("no_worker");
    assertThat(jobs.get(look).preview()).isTrue();
    assertThat(jobs.get(load).preview()).isNull();
  }

  @Test
  void onlyACallerWithTheRightMayNameWhomAJobIsFor() {
    // "etl-tool" holds a named submit token without submit-on-behalf: what it names is ignored.
    String sneaky = submitAs("etl-tool", "sneaky", "alice", "finance", null);
    assertThat(jobs.get(sneaky).owner()).isEqualTo("etl-tool");
    assertThat(jobs.get(sneaky).project()).isNull();
    // So it can't dodge its own limit by naming others: two running, the third waits for etl-tool.
    running(submitAs("etl-tool", "t-1", "bob", null, null));
    running(submitAs("etl-tool", "t-2", "carol", null, null));
    String third = submitAs("etl-tool", "t-3", "dave", null, null);
    dispatcher.dispatchOnce();
    assertThat(jobs.get(third).placement()).contains("etl-tool has 2 jobs running");
    // The admin token and the Pentaho server's token have the right.
    assertThat(jobs.get(submitAs("admin", "for-alice", "alice", "ops", null)).owner()).isEqualTo("alice");
    assertThat(jobs.get(submitAs("pentaho", "for-bob", "bob", "ops", null)).project()).isEqualTo("ops");
  }
}
