package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.EndedJobs;
import io.github.rmansoor.tray.jobs.JobRepository;
import io.github.rmansoor.tray.jobs.JobState;
import io.github.rmansoor.tray.jobs.Why;
import io.github.rmansoor.tray.runs.LostReason;
import java.time.Duration;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

/** What Tray keeps of jobs that have ended: no parameter or variable values, and after a while nothing. */
class EndedJobsTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String VALUES = "{\"A\":\"s3cret \\\"quoted\\\", with: \\\"B\\\":\\\"x\\\"\",\"EMPTY\":\"\"}";

  @Autowired JobRepository jobs;
  @Autowired EndedJobs ended;
  @Autowired JdbcTemplate template;

  @BeforeEach
  void noAttempts() {
    jdbc.sql("DELETE FROM tray_job_attempt").update();
  }

  private String submit() throws Exception {
    return JSON.readTree(body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("""
            {"kind":"job","source":{"type":"file","path":"/etl/a.kjb"},"maxAttempts":2,
             "parameters":{"A":"s3cret \\"quoted\\"","EMPTY":""},"variables":{"V":"s3cret"}}"""))
        .andExpect(status().isCreated()))).get("jobId").asText();
  }

  private String stored(String id) {
    return jdbc.sql("SELECT parameters || ' ' || variables FROM tray_job WHERE job_id = ?").param(id).query(String.class).single();
  }

  @Test
  void valuesAreGoneAsSoonAsAJobHasEndedHoweverItEnded() throws Exception {
    Consumer<String> running = id -> {
      assertThat(jobs.claim(id, "w1", clock.instant(), "w1")).isTrue();
      assertThat(jobs.markRunning(id, "w1", "c1", clock.instant())).isTrue();
      assertThat(stored(id)).as("a running job may need them for another attempt").contains("s3cret");
    };
    for (JobState to : new JobState[] {JobState.FINISHED, JobState.FAILED, JobState.CANCELLED, JobState.LOST}) {
      String id = submit();
      running.accept(id);
      if (to == JobState.FINISHED || to == JobState.FAILED) {
        assertThat(jobs.markEnded(id, "w1", "c1", to, null, clock.instant(), Why.NONE)).isTrue();
      } else {
        assertThat(jobs.endActive(id, JobState.RUNNING, "w1", to, clock.instant(), Why.of(Why.CANCELLED, "why"))).isTrue();
      }
      assertThat(stored(id)).isEqualTo("{\"A\":null,\"EMPTY\":null} {\"V\":null}");
      JsonNode job = JSON.readTree(body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk())));
      assertThat(job.get("parameterNames").toString()).isEqualTo("[\"A\",\"EMPTY\"]");
      assertThat(job.get("variableNames").toString()).isEqualTo("[\"V\"]");
    }
    String refused = submit();
    assertThat(jobs.finish(refused, JobState.QUEUED, JobState.FAILED, clock.instant(), Why.of(Why.NO_WORKER_LEFT, "refused"))).isTrue();
    assertThat(stored(refused)).doesNotContain("s3cret");
    String cancelled = submit();
    mvc.perform(post("/api/v1/jobs/{id}/cancel", cancelled).header("Authorization", "Bearer " + SUBMIT_TOKEN)).andExpect(status().isOk());
    assertThat(stored(cancelled)).doesNotContain("s3cret");
  }

  @Test
  void aLostJobWithAttemptsLeftKeepsItsValues() throws Exception {
    String id = submit();
    jobs.claim(id, "w1", clock.instant(), "w1");
    assertThat(jobs.requeueLost(id, JobState.DISPATCHED, "w1", Why.lost(LostReason.WORKER_GONE, "lost"))).isTrue();
    ended.cleanUp();
    assertThat(stored(id)).contains("s3cret");
  }

  private void older(int count, String state, Duration age) {
    String[] ids = new String[count];
    for (int i = 0; i < count; i++) {
      ids[i] = java.util.UUID.randomUUID().toString();
    }
    var at = clock.instant().minus(age).atOffset(java.time.ZoneOffset.UTC);
    template.batchUpdate("""
        INSERT INTO tray_job (job_id, state, kind, name, source_type, source_path, parameters, variables, required_labels,
          priority, max_attempts, attempts, submitted_at, submitted_by, ended_at)
        VALUES (?, ?, 'job', 'a', 'file', '/a.kjb', ?, '{}', '{}', 5, 1, 1, ?, 'submitter', ?)""",
        java.util.List.of(ids), 1000, (ps, id) -> {
          ps.setString(1, id);
          ps.setString(2, state);
          ps.setString(3, VALUES);
          ps.setObject(4, at);
          ps.setObject(5, state.equals("QUEUED") ? null : at);
        });
    template.batchUpdate("""
        INSERT INTO tray_job_attempt (job_id, attempt, counted, ended_at, outcome) VALUES (?, 1, TRUE, ?, 'FINISHED')""",
        java.util.List.of(ids), 1000, (ps, id) -> {
          ps.setString(1, id);
          ps.setObject(2, at);
        });
  }

  private int count(String sql) {
    return jdbc.sql("SELECT COUNT(*) FROM " + sql).query(Integer.class).single();
  }

  /** {@code -Dtray.test.ended-jobs=200000} tries it with many. */
  @Test
  void jobsThatEndedUnderAnOlderTrayLoseTheirValuesOnceAndOldOnesGo() {
    int many = Integer.getInteger("tray.test.ended-jobs", 1201);
    older(many, "FINISHED", Duration.ofDays(13));
    older(many, "LOST", Duration.ofDays(15));
    older(3, "QUEUED", Duration.ofDays(40));
    long start = System.nanoTime();
    ended.cleanUp();
    System.out.println("cleaned up " + 2 * many + " ended jobs in " + Duration.ofNanos(System.nanoTime() - start).toMillis() + " ms");
    assertThat(count("tray_job WHERE state = 'LOST'")).isZero();
    assertThat(count("tray_job WHERE state = 'FINISHED'")).isEqualTo(many);
    assertThat(count("tray_job WHERE parameters = '{\"A\":null,\"EMPTY\":null}'")).isEqualTo(many);
    assertThat(count("tray_job WHERE state = 'QUEUED' AND parameters LIKE '%s3cret%'")).as("waiting jobs stay").isEqualTo(3);
    assertThat(count("tray_job_attempt")).isEqualTo(many + 3);
    assertThat(jobs.dropLeftValues("")).as("nothing left to do").isNull();
    clock.advance(Duration.ofDays(2));
    ended.cleanUp();
    assertThat(count("tray_job")).isEqualTo(3);
  }
}
