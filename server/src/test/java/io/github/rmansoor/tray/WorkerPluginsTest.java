package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

/** Workers report their installed plugins at registration (CWDI-364). */
class WorkerPluginsTest extends ApiTestSupport {

  static final String PLUGINS = """
      [{"id":"cdc-plugin","version":"1.2.0","source":"plugin-manager","folder":"plugins/cdc-plugin",
        "steps":["CdcInput","CdcOutput"],"jobEntries":[]},
       {"id":"kettle-json-plugin","source":"folder","folder":"plugins/kettle-json-plugin","steps":["JsonInput"]}]""";

  static String withPlugins(String registration, String pluginsJson) {
    return registration.substring(0, registration.lastIndexOf('}')) + ",\"plugins\":" + pluginsJson + "}";
  }

  @Test
  void adminsSeeTheReportedPlugins() throws Exception {
    register(withPlugins(registration("w1"), PLUGINS)).andExpect(status().isOk());

    ResultActions one = adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.plugins", hasSize(2)))
        .andExpect(jsonPath("$.plugins[0].id").value("cdc-plugin"))
        .andExpect(jsonPath("$.plugins[0].version").value("1.2.0"))
        .andExpect(jsonPath("$.plugins[0].source").value("plugin-manager"))
        .andExpect(jsonPath("$.plugins[0].steps", contains("CdcInput", "CdcOutput")))
        .andExpect(jsonPath("$.plugins[1].source").value("folder"))
        .andExpect(jsonPath("$.plugins[1].version").doesNotExist());
    assertMatches("WorkerDetail", body(one));
    ResultActions all = adminGet("/api/v1/workers").andExpect(jsonPath("$.workers[0].plugins", hasSize(2)));
    assertMatchesResponse("/workers", "get", 200, body(all));
  }

  @Test
  void olderPluginsThatSendNothingStillRegister() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.plugins").doesNotExist());
  }

  @Test
  void eachRegistrationReplacesTheListAndHeartbeatsKeepIt() throws Exception {
    register(withPlugins(registration("w1"), PLUGINS)).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(15));
    beat("w1", heartbeat(1, 0)).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.plugins", hasSize(2)));

    // a restart with one plugin fewer
    register(withPlugins(registration("w1"), "[{\"id\":\"cdc-plugin\",\"version\":\"1.3.0\",\"source\":\"plugin-manager\"}]"))
        .andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.plugins", hasSize(1)))
        .andExpect(jsonPath("$.plugins[0].version").value("1.3.0"));

    // a restart with an older worker plugin: not reported, not an empty list
    register(registration("w1")).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.plugins").doesNotExist());
  }

  @Test
  void anEmptyListIsKeptAsReportedNone() throws Exception {
    register(withPlugins(registration("w1"), "[]")).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.plugins", hasSize(0)));
  }

  @Test
  void theListIsValidated() throws Exception {
    String tooMany = IntStream.range(0, 257).mapToObj(i -> "{\"id\":\"p" + i + "\",\"source\":\"folder\"}")
        .collect(Collectors.joining(",", "[", "]"));
    register(withPlugins(registration("w1"), tooMany))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(containsString("plugins")));
    register(withPlugins(registration("w1"), "[{\"id\":\"p\",\"source\":\"somewhere\"}]")).andExpect(status().isBadRequest());
    register(withPlugins(registration("w1"), "[{\"source\":\"folder\"}]")).andExpect(status().isBadRequest());
    register(withPlugins(registration("w1"), "[null]")).andExpect(status().isBadRequest());
    register(withPlugins(registration("w1"), "[{\"id\":\"" + "x".repeat(129) + "\",\"source\":\"folder\"}]"))
        .andExpect(status().isBadRequest());
    String manySteps = IntStream.range(0, 129).mapToObj(i -> "\"S" + i + "\"").collect(Collectors.joining(",", "[", "]"));
    register(withPlugins(registration("w1"), "[{\"id\":\"p\",\"source\":\"folder\",\"steps\":" + manySteps + "}]"))
        .andExpect(status().isBadRequest());
    adminGet("/api/v1/workers").andExpect(jsonPath("$.workers", hasSize(0)));
  }

  @Test
  void onlyAdminsReadThePlugins() throws Exception {
    register(withPlugins(registration("w1"), PLUGINS)).andExpect(status().isOk());
    for (String token : new String[] {WORKER_TOKEN, SUBMIT_TOKEN}) {
      mvc.perform(get("/api/v1/workers").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
      mvc.perform(get("/api/v1/workers/{id}", "w1").header("Authorization", "Bearer " + token))
          .andExpect(status().isForbidden());
    }
    mvc.perform(get("/api/v1/workers/{id}", "w1")).andExpect(status().isUnauthorized());
  }
}
