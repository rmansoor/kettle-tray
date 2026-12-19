package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.DispatchTest.StubCarte;
import io.github.rmansoor.tray.jobs.Dispatcher;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/**
 * CWDI-341: when a heartbeat frees a slot, Tray sends the next job at once instead of with its next dispatch pass. The
 * regular pass comes only every hour here, so whatever is sent within seconds was sent because of the heartbeat.
 */
@TestPropertySource(properties = {
    "tray.dispatch.enabled=true",
    "tray.dispatch.interval=1h",
    "tray.dev-mode=true",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    "tray.carte.allow-http=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.workers.read-timeout=1s"})
class DispatchAtOnceTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired Dispatcher dispatcher;

  private StubCarte carte;
  private long seq;

  @AfterEach
  void stopCarte() {
    if (carte != null) {
      carte.server.stop(0);
    }
  }

  private void beat(int slotsInUse, String runsJson) throws Exception {
    beat("w1", """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":0.5,"threadCount":90,"uptimeMs":60000,"slotsInUse":%d},"runs":[%s]}"""
        .formatted(++seq, slotsInUse, runsJson)).andExpect(status().isOk());
  }

  private static String run(String carteId, String jobId, String status, String endedAt) {
    return """
        {"carteId":"%s","kind":"trans","name":"load_dw","status":"%s","startedAt":"2026-12-08T10:00:01Z"%s,
         "trayJobId":"%s"}""".formatted(carteId, status, endedAt == null ? "" : ",\\"endedAt\\":\\"" + endedAt + "\\"", jobId);
  }

  private String submit() throws Exception {
    String answer = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/etl/load_dw.ktr\"}}"))
        .andExpect(status().isCreated()));
    return JSON.readTree(answer).get("jobId").asText();
  }

  private static boolean within(long ms, BooleanSupplier done) throws InterruptedException {
    long end = System.nanoTime() + ms * 1_000_000;
    while (System.nanoTime() < end) {
      if (done.getAsBoolean()) {
        return true;
      }
      Thread.sleep(10);
    }
    return done.getAsBoolean();
  }

  @Test
  void theNextJobGoesOutAsSoonAsAHeartbeatSaysARunEnded() throws Exception {
    carte = new StubCarte();
    carte.numbered = true;
    register(registration("w1", "w1", carte.url(), "{\"region\":\"eu\"}")).andExpect(status().isOk());
    beat(3, ""); // one slot of four free
    String first = submit();
    submit();
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);

    beat(4, run("carte-1", first, "Running", null));
    Thread.sleep(300);
    assertThat(carte.bodies).as("no slot is free: nothing more is sent").hasSize(1);

    long ended = System.nanoTime();
    beat(3, run("carte-1", first, "Finished", "2026-12-08T10:00:09Z"));
    assertThat(within(3_000, () -> carte.bodies.size() == 2)).as("sent after the heartbeat, not an hour later")
        .isTrue();
    assertThat((System.nanoTime() - ended) / 1_000_000).isLessThan(3_000);
    Thread.sleep(300);
    assertThat(carte.bodies).as("never more runs than slots").hasSize(2);
  }

  @Test
  void aHeartbeatThatFreesNothingSendsNothing() throws Exception {
    carte = new StubCarte();
    register(registration("w1", "w1", carte.url(), "{\"region\":\"eu\"}")).andExpect(status().isOk());
    beat(4, ""); // every slot busy with runs Tray didn't send
    submit();
    beat(4, "");
    Thread.sleep(500);
    assertThat(carte.bodies).isEmpty();

    beat(3, ""); // one of them ended: a slot is free
    assertThat(within(3_000, () -> carte.bodies.size() == 1)).isTrue();
  }
}
