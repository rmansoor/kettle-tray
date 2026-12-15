package io.github.rmansoor.tray.legacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import io.github.rmansoor.tray.registry.AddressRange;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerAddressRules;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** CWDI-180: where the status poll may send the {@code tray.carte.*} login. Any legacy registrant picks the address. */
@ExtendWith(OutputCaptureExtension.class)
class LegacyPollerCredentialsTest {

  private static final String PASSWORD = "cluster-pass";
  private static final List<String> LOOPBACK = List.of("127.0.0.0/8");

  private final List<HttpServer> servers = new ArrayList<>();
  /** The Authorization header of every request a stub host received ("none" without one). */
  private final List<String> received = new CopyOnWriteArrayList<>();
  private final RegistryService registry = mock(RegistryService.class);

  @AfterEach
  void stop() {
    servers.forEach(s -> s.stop(0));
  }

  @Test
  void withoutWorkerRangesNothingIsScheduledOrPolledAndTheLogSaysWhy(CapturedOutput log) throws Exception {
    LegacyPoller poller = poller(List.of(), "cluster", true, "http://127.0.0.1:" + host(null));

    assertThat(scheduled(poller)).isZero();
    assertThat(poller.pollAll()).isZero();
    assertThat(received).isEmpty();
    assertThat(log).contains("Legacy status polling is OFF").contains("tray.workers.allowed-cidrs is empty");
  }

  @Test
  void withWorkerRangesThePollIsScheduled() {
    assertThat(scheduled(poller(LOOPBACK, "cluster", false, "https://127.0.0.1:1"))).isEqualTo(1);
  }

  @Test
  void aWorkerOutsideTheRangesIsNeverPolled() throws Exception {
    LegacyPoller poller = poller(List.of("10.20.0.0/16"), "cluster", true, "http://127.0.0.1:" + host(null));

    assertThat(poller.pollAll()).isZero();
    assertThat(received).isEmpty();
  }

  @Test
  void theLoginIsNotSentOverHttpByDefault(CapturedOutput log) throws Exception {
    LegacyPoller poller = poller(LOOPBACK, "cluster", false, "http://127.0.0.1:" + host(null));

    assertThat(poller.pollAll()).isZero();
    assertThat(received).isEmpty();
    assertThat(log).contains("tray.legacy.poll-allow-http=true").doesNotContain(PASSWORD);
  }

  @Test
  void theLoginGoesOverHttpOnlyWhenAllowedWithAWarning(CapturedOutput log) throws Exception {
    LegacyPoller poller = poller(LOOPBACK, "cluster", true, "http://127.0.0.1:" + host(null));

    assertThat(log).contains("tray.legacy.poll-allow-http is on").doesNotContain(PASSWORD);
    assertThat(poller.pollAll()).isEqualTo(1);
    assertThat(received).singleElement().asString().startsWith("Basic ");
  }

  @Test
  void withoutALoginAnHttpWorkerIsPolledWithoutAHeader() throws Exception {
    LegacyPoller poller = poller(LOOPBACK, "", false, "http://127.0.0.1:" + host(null));

    assertThat(poller.pollAll()).isEqualTo(1);
    assertThat(received).containsExactly("none");
  }

  @Test
  void theLoginIsSentOverHttpsByDefault() throws Exception {
    WorkerDialer dialer = mock(WorkerDialer.class);
    URI uri = URI.create("https://etl-box:8081");
    when(dialer.target(any())).thenReturn(new WorkerTarget(uri, "etl-box", InetAddress.getLoopbackAddress()));

    assertThat(poller(dialer, LOOPBACK, "cluster", false, uri.toString()).pollAll()).isEqualTo(1);

    ArgumentCaptor<ClassicHttpRequest> sent = ArgumentCaptor.forClass(ClassicHttpRequest.class);
    verify(dialer).execute(any(), sent.capture(), any());
    assertThat(sent.getValue().getFirstHeader("Authorization").getValue()).startsWith("Basic ");
    assertThat(sent.getValue().getUri().getScheme()).isEqualTo("https");
  }

  @Test
  void aRedirectIsNotFollowed() throws Exception {
    // Both targets are inside the allowed ranges, so the ranges don't keep the poll away from them. The HTTP client
    // itself won't take a login to another host, so the same-host redirect is the one that proves the dialer's rule.
    String otherHost = "http://127.0.0.1:" + host(null) + "/kettle/status/?xml=Y";
    for (String location : List.of(otherHost, "/kettle/status/elsewhere")) {
      received.clear();

      assertThat(poller(LOOPBACK, "cluster", true, "http://127.0.0.1:" + host(location)).pollAll()).isZero();

      assertThat(received).as("only the worker's first answer, not " + location).hasSize(1);
    }
    verify(registry, never()).legacyStatus(any(), any());
  }

  private LegacyPoller poller(List<String> cidrs, String username, boolean allowHttp, String url) {
    var rules = new WorkerAddressRules(true, cidrs.stream().map(AddressRange::parse).toList());
    var dialer = new WorkerDialer(rules, InetAddress::getAllByName, Duration.ofSeconds(2), Duration.ofSeconds(2));
    return poller(dialer, cidrs, username, allowHttp, url);
  }

  private LegacyPoller poller(WorkerDialer dialer, List<String> cidrs, String username, boolean allowHttp, String url) {
    WorkerRepository workers = mock(WorkerRepository.class);
    when(workers.findByStates(any())).thenReturn(List.of(new WorkerRow("legacy-w", "w", url, null, null, null, 1, null,
        0, "{}", WorkerState.ONLINE, WorkerState.ONLINE, true, true, null, Instant.EPOCH, null, null, -1, null, null)));
    TrayProperties props = mock(TrayProperties.class);
    when(props.workers()).thenReturn(new TrayProperties.Workers(cidrs, Duration.ofSeconds(2), Duration.ofSeconds(2)));
    when(props.carte()).thenReturn(new TrayProperties.Carte(username, PASSWORD, false));
    return new LegacyPoller(workers, registry, dialer, props,
        new LegacyProperties("cluster", "legacy-pass-123", Duration.ofHours(1), allowHttp));
  }

  private static int scheduled(LegacyPoller poller) {
    ScheduledTaskRegistrar tasks = new ScheduledTaskRegistrar();
    poller.configureTasks(tasks);
    return tasks.getFixedDelayTaskList().size();
  }

  /** A host that records what it is sent, and answers a status page or a redirect to {@code location}. */
  private int host(String location) throws IOException {
    HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    s.createContext("/kettle/status/", ex -> {
      String auth = ex.getRequestHeaders().getFirst("Authorization");
      received.add(auth == null ? "none" : auth);
      byte[] body = "<serverstatus/>".getBytes(StandardCharsets.UTF_8);
      if (location != null && !ex.getRequestURI().getPath().endsWith("/elsewhere")) {
        ex.getResponseHeaders().add("Location", location);
        ex.sendResponseHeaders(302, -1);
      } else {
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
      }
      ex.close();
    });
    s.start();
    servers.add(s);
    return s.getAddress().getPort();
  }
}
