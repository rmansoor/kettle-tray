package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.jobs.Dispatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/** CWDI-236: a worker Tray may not send the Carte login to says so itself, before any job fails on it. */
@TestPropertySource(properties = {
    "tray.workers.allowed-cidrs=10.20.0.0/16",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass"})
@ExtendWith(OutputCaptureExtension.class)
class DispatchProblemTest extends ApiTestSupport {

  @Autowired Dispatcher dispatcher;

  @Test
  void theWorkerTheLogAndTheJobAllSayWhy(CapturedOutput log) throws Exception {
    register(registration("w1", "w1", "http://10.20.0.5:8081", "{}")).andExpect(status().isOk());
    beat("w1", heartbeat(1, 0)).andExpect(status().isOk());

    var r = adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.dispatchProblem").value(containsString("tray.carte.allow-http=true")));
    ContractValidator.assertMatches("WorkerDetail", body(r));
    adminGet("/api/v1/workers").andExpect(jsonPath("$.workers[0].dispatchProblem").exists());
    assertThat(log).contains("worker=w1 can't be sent jobs.").contains("its address isn't https");

    mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN).contentType(MediaType.APPLICATION_JSON)
        .content("{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/etl/a.kjb\"}}")).andExpect(status().isCreated());
    assertThat(dispatcher.dispatchOnce()).isZero();
    adminGet("/api/v1/jobs").andExpect(jsonPath("$.jobs[0].error").value(containsString("its address isn't https")));
  }

  @Test
  void aWorkerTrayCanSignInToHasNoProblem() throws Exception {
    register(registration("old", "old", "https://10.20.0.5:8081", "{}")).andExpect(status().isOk());
    register(registration("new", "new", "http://10.20.0.6:8081", "{}")
        .replace("\"startedAt\":", "\"capabilities\":[\"signed-dispatch\"],\"startedAt\":")).andExpect(status().isOk());
    for (String id : new String[] {"old", "new"}) {
      adminGet("/api/v1/workers/{id}", id).andExpect(jsonPath("$.dispatchProblem").doesNotExist());
    }
  }
}
