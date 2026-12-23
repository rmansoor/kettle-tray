package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.WorkerPluginsTest.PLUGINS;
import static io.github.rmansoor.tray.WorkerPluginsTest.withPlugins;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.jobs.JobSupervisor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-365: a job goes only to workers whose reported plugins provide the steps it declares. */
@TestPropertySource(properties = {"tray.dev-mode=true"})
class MissingPluginsDispatchTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CDC = "{\"id\":\"cdc-plugin\",\"steps\":[\"CdcInput\"]}";
  private static final String MASKING = "{\"id\":\"data-masking-plugin\",\"steps\":[\"DataMasking\"]}";

  @Autowired Dispatcher dispatcher;
  @Autowired JobSupervisor supervisor;

  @Test
  void aJobThatUsesTheCdcStepIsPlacedOnlyOnAWorkerWithTheCdcPlugin() throws Exception {
    online("bare", "[{\"id\":\"kettle-json-plugin\",\"source\":\"folder\",\"steps\":[\"JsonInput\"]}]", 0);
    online("cdc", PLUGINS, 3); // busier, but the only one with the plugin
    String id = submit("\"plugins\":[" + CDC + "]");

    JsonNode where = placement(id);
    assertThat(where.get("workerId").asText()).isEqualTo("cdc");
    assertThat(candidate(where, "bare").get("excludedBecause").asText()).isEqualTo("missing plugins: cdc-plugin");
  }

  @Test
  void withoutAWorkerThatHasThemTheJobWaitsAndNamesThePlugins() throws Exception {
    online("w1", PLUGINS, 0); // has cdc, lacks masking
    online("w2", "[]", 0); // reported none installed: lacks both
    String id = submit("\"plugins\":[" + CDC + "," + MASKING + "]");

    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("missing_plugins");
    assertThat(texts(j.get("missingPlugins"))).as("the worker that lacks the fewest").containsExactly("data-masking-plugin");
    assertThat(texts(j.get("plugins").findValues("id"))).containsExactly("cdc-plugin", "data-masking-plugin");
    assertThat(j.get("placement").asText()).contains("w1 missing plugins: data-masking-plugin");
    assertThat(j.get("expectedWait")).as("no worker can take it yet").isNull();
    assertMatches("Job", j.toString());
  }

  @Test
  void aStepFromAnyOfTheWorkersPluginsCountsAndAPluginWithoutStepsIsMatchedByItsId() throws Exception {
    online("w1", PLUGINS, 0);
    // packaged under another id, but its step is there; and a plugin named by id only
    String id = submit("\"plugins\":[{\"id\":\"cdc-plugin-ee\",\"steps\":[\"CdcOutput\"]},"
        + "{\"id\":\"kettle-json-plugin\"}]");
    assertThat(placement(id).get("workerId").asText()).isEqualTo("w1");

    String other = submit("\"plugins\":[{\"id\":\"cdc-plugin\",\"jobEntries\":[\"CdcSnapshot\"]}]");
    assertThat(candidate(placement(other), "w1").get("excludedBecause").asText()).isEqualTo("missing plugins: cdc-plugin");
  }

  @Test
  void workersThatReportNoPluginsArentChecked() throws Exception {
    register(registration("old")).andExpect(status().isOk()); // a Tray plugin older than CWDI-364
    beat("old", heartbeat(1, 0)).andExpect(status().isOk());
    String id = submit("\"plugins\":[" + CDC + "]");
    assertThat(placement(id).get("workerId").asText()).isEqualTo("old");
  }

  @Test
  void aJobThatDeclaresNoPluginsGoesAnywhere() throws Exception {
    online("w1", "[]", 0);
    String id = submit(null);
    assertThat(placement(id).get("workerId").asText()).isEqualTo("w1");
    assertThat(job(id).get("plugins")).isNull();
  }

  @Test
  void busyWorkersThatHaveThePluginsComeFirst() throws Exception {
    online("full", PLUGINS, 4); // every slot in use
    online("bare", "[]", 0);
    String id = submit("\"plugins\":[" + CDC + "]");
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("waitingCode").asText()).as("it takes the job once a slot is free").isEqualTo("all_busy");
    assertThat(j.get("missingPlugins")).isNull();
  }

  @Test
  void itFailsOnceItsTimeLimitHasPassedSinceItWasSubmitted() throws Exception {
    online("w1", "[]", 0);
    String limited = submit("\"timeoutSeconds\":600,\"plugins\":[" + CDC + "]");
    String open = submit("\"plugins\":[" + CDC + "]");
    dispatcher.dispatchOnce();

    clock.advance(Duration.ofSeconds(599));
    assertThat(supervisor.superviseOnce()).isZero();
    assertThat(job(limited).get("state").asText()).isEqualTo("QUEUED");

    clock.advance(Duration.ofSeconds(1));
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    JsonNode j = job(limited);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("error").asText()).isEqualTo("no worker had the plugins it needs within 10m: cdc-plugin");
    assertThat(texts(j.get("missingPlugins"))).containsExactly("cdc-plugin");
    assertThat(j.get("waitingCode")).isNull();
    assertThat(job(open).get("state").asText()).as("without a time limit it keeps waiting").isEqualTo("QUEUED");
  }

  @Test
  void onceAWorkerHasThePluginsTheJobNoLongerWaitsForThemNorFailsAtItsLimit() throws Exception {
    online("w1", "[]", 0);
    String id = submit("\"timeoutSeconds\":600,\"plugins\":[" + CDC + "]");
    dispatcher.dispatchOnce();
    assertThat(texts(job(id).get("missingPlugins"))).containsExactly("cdc-plugin");

    online("w1", PLUGINS, 4); // restarted with the plugin installed, and busy
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("waitingCode").asText()).isEqualTo("all_busy");
    assertThat(j.get("missingPlugins")).isNull();
    clock.advance(Duration.ofMinutes(10));
    assertThat(supervisor.superviseOnce()).isZero();
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
  }

  @Test
  void theDeclaredPluginsAreValidated() throws Exception {
    for (String bad : new String[] {
        "[{\"steps\":[\"CdcInput\"]}]", "[null]", "[{\"id\":\"a, b\"}]", "[{\"id\":\"p\",\"steps\":[\"\"]}]",
        "[" + String.join(",", java.util.Collections.nCopies(65, CDC)) + "]"}) {
      post("{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/etl/a.ktr\"},\"plugins\":" + bad + "}")
          .andExpect(status().isBadRequest());
    }
  }

  private void online(String id, String pluginsJson, int slotsInUse) throws Exception {
    register(withPlugins(registration(id), pluginsJson)).andExpect(status().isOk());
    beat(id, heartbeat(1, slotsInUse)).andExpect(status().isOk());
  }

  private ResultActions post(String body) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/jobs")
        .header("Authorization", "Bearer " + SUBMIT_TOKEN).contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private String submit(String extra) throws Exception {
    String body = "{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/etl/load_dw.ktr\"}"
        + (extra == null ? "" : "," + extra) + "}";
    return JSON.readTree(body(post(body).andExpect(status().isCreated()))).get("jobId").asText();
  }

  private JsonNode job(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk())));
  }

  private JsonNode placement(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}/placement", id).andExpect(status().isOk())));
  }

  private static JsonNode candidate(JsonNode placement, String workerId) {
    for (JsonNode c : placement.get("candidates")) {
      if (c.get("workerId").asText().equals(workerId)) {
        return c;
      }
    }
    throw new AssertionError("no candidate " + workerId + " in " + placement);
  }

  private static List<String> texts(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.asText()));
    return out;
  }

  private static List<String> texts(List<JsonNode> nodes) {
    return nodes.stream().map(JsonNode::asText).toList();
  }
}
