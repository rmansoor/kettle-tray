package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.registry.Reaper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-180: PDI 9.x / 10.0 Cartes register through their {@code <masters>} entry. */
@TestPropertySource(properties = {"tray.legacy.username=cluster", "tray.legacy.password=legacy-pass-123"})
class LegacyRegistrationTest extends ApiTestSupport {

  @Autowired Reaper reaper;

  /** What a PDI 9.4 Carte sends: its own address and Carte account, plus activity dates. */
  static String detection(String host, int port, String webApp, String ssl) {
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <SlaveServerDetection><slaveserver><name>etl-box</name><hostname>%s</hostname><port>%d</port>
        <webAppName>%s</webAppName><username>cluster</username><password>Encrypted 2be98afc86aa7f2e4cb79ce10df81abdb</password>
        <proxy_hostname/><proxy_port/><non_proxy_hosts/><master>N</master><sslMode>%s</sslMode></slaveserver>
        <active>Y</active><last_active_date>2026/12/08 10:00:00.000</last_active_date><last_inactive_date/>
        </SlaveServerDetection>""".formatted(host, port, webApp, ssl);
  }

  private ResultActions legacy(String body, String user, String password) throws Exception {
    var r = post("/kettle/registerSlave/").contentType(MediaType.TEXT_XML).content(body.getBytes(StandardCharsets.UTF_8));
    if (user != null) {
      r.header("Authorization", "Basic " + Base64.getEncoder()
          .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
    }
    return mvc.perform(r);
  }

  @Test
  void anOldCarteRegistersAsALegacyWorkerWithoutLeaseOrSlots() throws Exception {
    legacy(detection("etl-box.example", 8081, "", "N"), "cluster", "legacy-pass-123")
        .andExpect(status().isOk())
        .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_XML))
        .andExpect(content().string(org.hamcrest.Matchers.containsString("<result>OK</result>")));

    ResultActions w = adminGet("/api/v1/workers/{id}", "legacy-etl-box.example-8081")
        .andExpect(jsonPath("$.legacy").value(true))
        .andExpect(jsonPath("$.name").value("etl-box"))
        .andExpect(jsonPath("$.advertisedUrl").value("http://etl-box.example:8081"))
        .andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.slots").value(0))
        .andExpect(jsonPath("$.leaseExpiresAt").isEmpty())
        .andExpect(jsonPath("$.snapshot").isEmpty())
        .andExpect(jsonPath("$.events[0].reason").value("registered (legacy)"));
    ContractValidator.assertMatches("WorkerDetail", body(w));
    assertThat(body(w)).doesNotContain("Encrypted").doesNotContain("2be98afc");

    // Legacy workers send no heartbeats: the reaper leaves them alone.
    clock.advance(Duration.ofMinutes(10));
    reaper.run();
    adminGet("/api/v1/workers/{id}", "legacy-etl-box.example-8081").andExpect(jsonPath("$.state").value("ONLINE"));
  }

  @Test
  void registeringAgainUpdatesTheAddress() throws Exception {
    legacy(detection("etl-box.example", 8081, "", "N"), "cluster", "legacy-pass-123").andExpect(status().isOk());
    legacy(detection("ETL-Box.example", 8081, "/kettle-app/", "Y"), "cluster", "legacy-pass-123")
        .andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "legacy-etl-box.example-8081")
        .andExpect(jsonPath("$.advertisedUrl").value("https://ETL-Box.example:8081/kettle-app"))
        .andExpect(jsonPath("$.events[0].reason").value("re-registered (legacy)"));
  }

  @Test
  void wrongOrMissingMastersCredentialsAreRefused() throws Exception {
    legacy(detection("etl-box.example", 8081, "", "N"), "cluster", "wrong")
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", "Basic realm=\"Tray\""));
    legacy(detection("etl-box.example", 8081, "", "N"), null, null).andExpect(status().isUnauthorized());
    // A bearer token for the modern API doesn't open it either.
    mvc.perform(post("/kettle/registerSlave/").header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.TEXT_XML).content(detection("etl-box.example", 8081, "", "N")))
        .andExpect(status().isUnauthorized());
    adminGet("/api/v1/workers").andExpect(jsonPath("$.workers").isEmpty());
  }

  @Test
  void dtdsAndExternalEntitiesAreRefused() throws Exception {
    String xxe = """
        <?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]>
        <SlaveServerDetection><slaveserver><name>&x;</name><hostname>h.example</hostname><port>8081</port>
        </slaveserver></SlaveServerDetection>""";
    legacy(xxe, "cluster", "legacy-pass-123")
        .andExpect(status().isBadRequest())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("<result>ERROR</result>")));
    legacy("<SlaveServerDetection/>", "cluster", "legacy-pass-123").andExpect(status().isBadRequest());
    legacy(detection("h.example", 99999, "", "N"), "cluster", "legacy-pass-123").andExpect(status().isBadRequest());
    legacy("x".repeat(70_000), "cluster", "legacy-pass-123").andExpect(status().isPayloadTooLarge());
    adminGet("/api/v1/workers").andExpect(jsonPath("$.workers").isEmpty());
  }

  @Test
  void anAddressTheRulesRejectIsRefused() throws Exception {
    legacy(detection("h.example", 8081, "", "N").replace("<hostname>h.example", "<hostname>169.254.169.254"),
        "cluster", "legacy-pass-123")
        .andExpect(status().isBadRequest());
  }

  @Test
  void aLegacyRegistrationCannotTakeOverAModernWorkersId() throws Exception {
    register(registration("legacy-h.example-8081")).andExpect(status().isOk());
    legacy(detection("h.example", 8081, "", "N"), "cluster", "legacy-pass-123").andExpect(status().isConflict());
    adminGet("/api/v1/workers/{id}", "legacy-h.example-8081").andExpect(jsonPath("$.legacy").value(false));
  }
}
