package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import io.github.rmansoor.tray.jobs.CarteClient.Refused;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import java.net.InetAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/** CWDI-236: which plugin workers may be sent the shared {@code tray.carte.*} login, starting and stopping runs. */
@ExtendWith(OutputCaptureExtension.class)
class CarteLoginTest {

  private static final List<String> RANGES = List.of("10.20.0.0/16");
  private static final String HTTPS = "https://etl-1:8081";
  private static final String HTTP = "http://etl-1:8081";

  private final WorkerDialer dialer = mock(WorkerDialer.class);
  private final WorkerRepository workers = mock(WorkerRepository.class);

  private static CarteLogin login(String username, List<String> cidrs, boolean allowHttp) {
    TrayProperties props = mock(TrayProperties.class);
    when(props.carte()).thenReturn(new TrayProperties.Carte(username, "cluster-pass", allowHttp));
    when(props.workers()).thenReturn(new TrayProperties.Workers(cidrs, Duration.ofSeconds(1), Duration.ofSeconds(1)));
    return new CarteLogin(props);
  }

  private static WorkerRow worker(String url, String capabilities) {
    return new WorkerRow("w1", "w1", url, null, null, null, 1, null, 4, "{}", WorkerState.ONLINE, WorkerState.ONLINE,
        true, false, null, Instant.EPOCH, null, null, -1, null, capabilities);
  }

  private CarteClient client(CarteLogin login, WorkerRow row, String secretHash) {
    when(workers.find("w1")).thenReturn(Optional.ofNullable(row));
    when(workers.findSigningHash("w1")).thenReturn(secretHash);
    doAnswer(i -> new WorkerTarget(URI.create(i.getArgument(0)), "etl-1", InetAddress.getLoopbackAddress()))
        .when(dialer).target(any());
    return new CarteClient(dialer, login, JsonMapper.builder().build(), workers, Clock.systemUTC());
  }

  /** Starts and stops a run, and returns the requests that went out. */
  private List<ClassicHttpRequest> startAndStop(CarteClient client, String dialled) throws Exception {
    client.start("w1", dialled, "job-1", "job", "file", "/etl/a.kjb", null, Map.of(), Map.of(), null);
    client.stop("w1", dialled, "job", "a", "carte-1");
    ArgumentCaptor<ClassicHttpRequest> sent = ArgumentCaptor.forClass(ClassicHttpRequest.class);
    verify(dialer, atLeast(0)).execute(any(), sent.capture(), any());
    return sent.getAllValues();
  }

  private void assertNothingSent(CarteLogin login, WorkerRow row, String dialled, String why) throws Exception {
    CarteClient client = client(login, row, null);
    var outcome = client.start("w1", dialled, "job-1", "job", "file", "/etl/a.kjb", null, Map.of(), Map.of(), null);
    assertThat(outcome).isInstanceOf(Refused.class);
    assertThat(((Refused) outcome).message()).contains(why);
    assertThat(client.stop("w1", dialled, "job", "a", "carte-1")).contains(why)
        .endsWith("so it couldn't ask Carte to stop the run");
    verify(dialer, never()).execute(any(), any(), any());
  }

  @Test
  void aWorkerThatChecksSignaturesNeverGetsTheLogin() throws Exception {
    // Even where every other rule would allow it.
    var sent = startAndStop(client(login("cluster", RANGES, true), worker(HTTPS, "signed-dispatch"), "ab".repeat(32)), HTTPS);
    assertThat(sent).hasSize(2).allSatisfy(r -> {
      assertThat(r.getFirstHeader("Authorization")).isNull();
      assertThat(r.getFirstHeader(CarteSigner.HEADER)).isNotNull();
    });
  }

  @Test
  void aSigningWorkerWithoutAStoredSecretIsRefusedRatherThanSentTheLogin() throws Exception {
    assertNothingSent(login("cluster", RANGES, true), worker(HTTPS, "signed-dispatch"), HTTPS,
        "Tray can't sign calls to this worker until its next report");
  }

  @Test
  void anOlderWorkerInsideTheRangesGetsTheLoginOverHttps() throws Exception {
    var sent = startAndStop(client(login("cluster", RANGES, false), worker(HTTPS, null), null), HTTPS);
    assertThat(sent).hasSize(2).allSatisfy(r -> {
      assertThat(r.getFirstHeader("Authorization").getValue()).startsWith("Basic ");
      assertThat(r.getFirstHeader(CarteSigner.HEADER)).isNull();
    });
  }

  @Test
  void withoutRangesNobodyGetsIt(CapturedOutput log) throws Exception {
    assertNothingSent(login("cluster", List.of(), true), worker(HTTPS, null), HTTPS, "tray.workers.allowed-cidrs is empty");
    assertThat(log).contains("Tray doesn't send the login to any worker").doesNotContain("cluster-pass");
  }

  @Test
  void plainHttpNeedsTheSettingWhichWarns(CapturedOutput log) throws Exception {
    assertNothingSent(login("cluster", RANGES, false), worker(HTTP, null), HTTP, "tray.carte.allow-http=true");
    assertThat(log).doesNotContain("tray.carte.allow-http is on");

    var sent = startAndStop(client(login("cluster", RANGES, true), worker(HTTP, null), null), HTTP);
    assertThat(sent).hasSize(2).allSatisfy(r -> assertThat(r.getFirstHeader("Authorization")).isNotNull());
    assertThat(log).contains("tray.carte.allow-http is on");
  }

  @Test
  void theAddressThatIsDialledDecidesNotTheWorkersNewestOne() throws Exception {
    assertNothingSent(login("cluster", RANGES, false), worker(HTTPS, null), HTTP, "isn't https");
  }

  @Test
  void withoutAnAccountOrAKnownWorkerNothingIsSent() throws Exception {
    assertNothingSent(login("", RANGES, true), worker(HTTPS, null), HTTPS, "tray.carte.username is empty");
    assertNothingSent(login("cluster", RANGES, true), null, HTTPS, "no longer knows this worker");
  }

  @Test
  void theLoginItselfRefusesToBeMisplaced() {
    HttpGet get = new HttpGet(HTTPS);
    assertThatThrownBy(() -> login("cluster", RANGES, true).addTo(get, worker(HTTPS, "signed-dispatch"), HTTPS))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> login("cluster", RANGES, false).addTo(get, worker(HTTP, null), HTTP))
        .isInstanceOf(IllegalStateException.class);
    assertThat(get.getFirstHeader("Authorization")).isNull();
  }

  @Test
  void aCarteLoginPromptFromASigningWorkerSaysToUpgradeItsEngine() {
    CarteClient client = client(login("cluster", RANGES, false), worker(HTTPS, "signed-dispatch"), "ab".repeat(32));
    assertThat(client.classify(422, "{\"error\":\"cannot_start\",\"reason\":\"start_steps_failed\",\"message\":\"m\"}",
        true, true)).isEqualTo(new CarteClient.CannotStart("start_steps_failed", "the worker can't start the run: m"));
    assertThat(client.classify(422, "{\"error\":\"other\"}", true, false)).as("only cannot_start").isInstanceOf(Refused.class);
    assertThat(((Refused) client.classify(401, "<html>", true, false)).message()).contains("Upgrade the engine");
    assertThat(((Refused) client.classify(401, "<html>", false, false)).message()).contains("check tray.carte.username");
  }
}
