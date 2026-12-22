package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.Dispatcher;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/**
 * CWDI-328: a job that only Tray's own settings keep from its worker waits, and says an administrator must act. Here
 * the worker's Tray plugin is older than CWDI-217, so Tray would sign in with the shared Carte login, which it sends
 * only once {@code tray.workers.allowed-cidrs} says where workers live.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    "tray.carte.allow-http=true",
    "tray.workers.read-timeout=1s"})
class SettingMissingDispatchTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired Dispatcher dispatcher;

  @Test
  void aJobTraysSettingsKeepFromItsWorkerWaitsAndSaysAnAdministratorMustAct() throws Exception {
    register(registration("old", "old", "http://127.0.0.1:9", "{\"region\":\"eu\"}")).andExpect(status().isOk());
    beat("old", """
        {"seq":1,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":0.5,"threadCount":90,"uptimeMs":60000,"slotsInUse":0},"runs":[]}""").andExpect(status().isOk());
    String answer = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/etl/load_dw.ktr\"}}"))
        .andExpect(status().isCreated()));
    String id = JSON.readTree(answer).get("jobId").asText();

    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("setting_missing");
    assertThat(j.get("placement").asText()).as("the details, for administrators").contains("tray.workers.allowed-cidrs");

    // still the setting on the next passes, also once the worker may be asked again
    dispatcher.dispatchOnce();
    assertThat(job(id).get("waitingCode").asText()).isEqualTo("setting_missing");
    clock.advance(Duration.ofMinutes(2));
    dispatcher.dispatchOnce();
    j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("setting_missing");
  }

  private JsonNode job(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk())));
  }
}
