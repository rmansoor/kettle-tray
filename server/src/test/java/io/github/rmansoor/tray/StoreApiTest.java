package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/** CWDI-463: GET /api/v1/store says the database and whether moving it would lose work, and nothing secret. */
class StoreApiTest extends ApiTestSupport {

  @Test
  void anEmptyQueueIsSafeToSwitchAndAQueuedJobIsNot() throws Exception {
    var empty = adminGet("/api/v1/store").andExpect(status().isOk())
        .andExpect(jsonPath("$.mode").value("evaluation"))
        .andExpect(jsonPath("$.queued").value(0))
        .andExpect(jsonPath("$.safeToSwitch").value(true));
    String body = body(empty);
    ContractValidator.assertMatches("StoreStatus", body);
    assertThat(body).doesNotContain("jdbc:").doesNotContain("password").doesNotContain(ADMIN_TOKEN);

    mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/etl/a.kjb\"},\"priority\":5}"))
        .andExpect(status().isCreated());
    adminGet("/api/v1/store").andExpect(jsonPath("$.queued").value(1)).andExpect(jsonPath("$.safeToSwitch").value(false));
  }

  @Test
  void onlyAnAdminMayAsk() throws Exception {
    mvc.perform(get("/api/v1/store").header("Authorization", "Bearer " + SUBMIT_TOKEN)).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/store")).andExpect(status().isUnauthorized());
  }
}
