package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.tray.legacy.CarteServerStatus;
import io.github.rmansoor.tray.legacy.LegacyPoller;
import io.github.rmansoor.tray.registry.Reaper;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/** CWDI-180 part 2: Tray polls legacy workers' /kettle/status/?xml=Y; an answer counts as a heartbeat. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.legacy.username=cluster",
    "tray.legacy.password=legacy-pass-123",
    "tray.legacy.poll-interval=1h",
    "tray.legacy.poll-allow-http=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass"})
class LegacyPollTest extends ApiTestSupport {

  static final String STATUS = """
      <?xml version="1.0" encoding="UTF-8"?>
      <serverstatus><statusdesc>Online</statusdesc><memory_free>1073741824</memory_free>
      <memory_total>4294967296</memory_total><cpu_cores>8</cpu_cores><cpu_process_time>12000000000</cpu_process_time>
      <uptime>360000</uptime><thread_count>77</thread_count><load_avg>1.5</load_avg><os_name>Linux</os_name>
      <os_version>5.15</os_version><os_arch>amd64</os_arch>
      <transstatuslist><transstatus><transname>a</transname><id>1</id><status_desc>Running</status_desc></transstatus>
      <transstatus><transname>b</transname><id>2</id><status_desc>Finished</status_desc></transstatus></transstatuslist>
      <jobstatuslist><jobstatus><jobname>j</jobname><id>3</id><status_desc>Running</status_desc></jobstatus></jobstatuslist>
      </serverstatus>""";

  @Autowired LegacyPoller poller;
  @Autowired Reaper reaper;

  HttpServer carte;
  volatile int answer = 200;
  volatile String page = STATUS;
  volatile String lastAuth;
  String id;

  @BeforeEach
  void oldCarte() throws Exception {
    carte = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    carte.createContext("/kettle/status", ex -> {
      lastAuth = ex.getRequestHeaders().getFirst("Authorization");
      byte[] b = page.getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(answer, answer == 200 ? b.length : -1);
      if (answer == 200) {
        ex.getResponseBody().write(b);
      }
      ex.close();
    });
    carte.start();
    int port = carte.getAddress().getPort();
    mvc.perform(post("/kettle/registerSlave/").contentType(MediaType.TEXT_XML)
            .header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString("cluster:legacy-pass-123".getBytes(StandardCharsets.UTF_8)))
            .content(LegacyRegistrationTest.detection("127.0.0.1", port, "", "N")))
        .andExpect(status().isOk());
    id = "legacy-127.0.0.1-" + port;
  }

  @AfterEach
  void stop() {
    carte.stop(0);
  }

  @Test
  void anAnswerCountsAsAHeartbeatWithFigures() throws Exception {
    assertThat(poller.pollAll()).isEqualTo(1);
    assertThat(lastAuth).isEqualTo("Basic " + Base64.getEncoder()
        .encodeToString("cluster:cluster-pass".getBytes(StandardCharsets.UTF_8)));
    var r = adminGet("/api/v1/workers/{id}", id)
        .andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.lastHeartbeatAt").value(T0.toString()))
        .andExpect(jsonPath("$.leaseExpiresAt").value(T0.plusSeconds(60).toString()))
        .andExpect(jsonPath("$.cpuCores").value(8))
        .andExpect(jsonPath("$.os").value("Linux 5.15 amd64"))
        .andExpect(jsonPath("$.snapshot.metrics.heapUsedBytes").value(3221225472L))
        .andExpect(jsonPath("$.snapshot.metrics.heapMaxBytes").value(4294967296L))
        .andExpect(jsonPath("$.snapshot.metrics.cpuProcessMillis").value(12000))
        .andExpect(jsonPath("$.snapshot.metrics.loadAverage").value(1.5))
        .andExpect(jsonPath("$.snapshot.metrics.threadCount").value(77))
        .andExpect(jsonPath("$.snapshot.runningCount").value(2))
        .andExpect(jsonPath("$.slots").value(0));
    ContractValidator.assertMatches("WorkerDetail", body(r));
  }

  @Test
  void aWorkerThatStopsAnsweringGoesStaleThenOfflineAndComesBack() throws Exception {
    poller.pollAll();
    answer = 500;
    clock.advance(Duration.ofSeconds(45));
    assertThat(poller.pollAll()).isZero();
    reaper.run();
    adminGet("/api/v1/workers/{id}", id).andExpect(jsonPath("$.state").value("STALE"));
    clock.advance(Duration.ofSeconds(20));
    reaper.run();
    adminGet("/api/v1/workers/{id}", id).andExpect(jsonPath("$.state").value("OFFLINE"));

    answer = 200;
    assertThat(poller.pollAll()).isEqualTo(1);
    adminGet("/api/v1/workers/{id}", id)
        .andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.events[0].reason").value("status poll answered"))
        .andExpect(jsonPath("$.events[0].actor").value("poller"));
  }

  @Test
  void aRefusedLoginLeavesTheWorkerAsItWas() throws Exception {
    answer = 401;
    assertThat(poller.pollAll()).isZero();
    adminGet("/api/v1/workers/{id}", id)
        .andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.lastHeartbeatAt").isEmpty());
  }

  @Test
  void aStatusWithoutMemoryFiguresStillCounts() throws Exception {
    page = "<serverstatus><statusdesc>Online</statusdesc><cpu_cores>4</cpu_cores></serverstatus>";
    assertThat(poller.pollAll()).isEqualTo(1);
    adminGet("/api/v1/workers/{id}", id)
        .andExpect(jsonPath("$.lastHeartbeatAt").value(T0.toString()))
        .andExpect(jsonPath("$.cpuCores").value(4))
        .andExpect(jsonPath("$.maxHeapBytes").doesNotExist());

    // A known heap size isn't lost when a later status leaves it out.
    page = STATUS;
    poller.pollAll();
    page = "<serverstatus/>";
    assertThat(poller.pollAll()).isEqualTo(1);
    adminGet("/api/v1/workers/{id}", id).andExpect(jsonPath("$.maxHeapBytes").value(4294967296L));
  }

  @Test
  void theStatusParserRefusesDtds() {
    assertThatThrownBy(() -> CarteServerStatus.parse(
        "<?xml version=\"1.0\"?><!DOCTYPE s [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><serverstatus>&x;</serverstatus>"
            .getBytes(StandardCharsets.UTF_8))).isInstanceOf(IllegalArgumentException.class);
    CarteServerStatus s = CarteServerStatus.parse("<serverstatus/>".getBytes(StandardCharsets.UTF_8));
    assertThat(s.memoryTotal()).isEqualTo(-1);
    assertThat(s.running()).isZero();
  }
}
