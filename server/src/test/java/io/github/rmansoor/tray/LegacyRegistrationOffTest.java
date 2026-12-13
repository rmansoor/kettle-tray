package io.github.rmansoor.tray;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/** CWDI-180: without tray.legacy.* the legacy intake is off. */
class LegacyRegistrationOffTest extends ApiTestSupport {

  @Test
  void isOffUnlessConfigured() throws Exception {
    mvc.perform(post("/kettle/registerSlave/").contentType(MediaType.TEXT_XML)
            .content(LegacyRegistrationTest.detection("h.example", 8081, "", "N")))
        .andExpect(status().isNotFound());
  }
}
