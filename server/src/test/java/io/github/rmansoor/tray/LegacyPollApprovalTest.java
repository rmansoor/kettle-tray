package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.tray.legacy.LegacyPoller;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/** CWDI-180: in approval mode the status poll, which carries the Carte login, waits for an admin's approval. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.approval-required=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.legacy.username=cluster",
    "tray.legacy.password=legacy-pass-123",
    "tray.legacy.poll-interval=1h",
    "tray.legacy.poll-allow-http=true",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass"})
class LegacyPollApprovalTest extends ApiTestSupport {

  @Autowired LegacyPoller poller;

  final AtomicInteger calls = new AtomicInteger();
  HttpServer carte;
  String id;

  @BeforeEach
  void oldCarte() throws Exception {
    carte = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    carte.createContext("/", ex -> {
      calls.incrementAndGet();
      byte[] b = LegacyPollTest.STATUS.getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    carte.start();
    int port = carte.getAddress().getPort();
    mvc.perform(post("/kettle/registerSlave/").contentType(MediaType.TEXT_XML)
            .headers(h -> h.setBasicAuth("cluster", "legacy-pass-123"))
            .content(LegacyRegistrationTest.detection("127.0.0.1", port, "", "N")))
        .andExpect(status().isOk());
    id = "legacy-127.0.0.1-" + port;
  }

  @AfterEach
  void stop() {
    carte.stop(0);
  }

  @Test
  void anUnapprovedWorkerIsListedButNotPolledUntilApproved() throws Exception {
    assertThat(poller.pollAll()).isZero();
    assertThat(calls).hasValue(0);
    adminGet("/api/v1/workers/{id}", id)
        .andExpect(jsonPath("$.state").value("PENDING"))
        .andExpect(jsonPath("$.lastHeartbeatAt").isEmpty());

    mvc.perform(post("/api/v1/workers/{id}/approve", id).header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk());
    assertThat(poller.pollAll()).isEqualTo(1);
    assertThat(calls).hasValue(1);
    adminGet("/api/v1/workers/{id}", id).andExpect(jsonPath("$.state").value("ONLINE"));
  }

  @Test
  void anUnapprovedWorkerIsNotPolledInAnyState() {
    // Reachable for workers Tray polled while they waited, before it stopped doing so.
    for (String state : List.of("PENDING", "ONLINE", "DRAINING", "STALE", "OFFLINE")) {
      jdbc.sql("UPDATE tray_worker SET state = ? WHERE worker_id = ?").params(state, id).update();
      assertThat(poller.pollAll()).as(state).isZero();
    }
    assertThat(calls).hasValue(0);
  }
}
