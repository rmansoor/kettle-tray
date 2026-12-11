package io.github.rmansoor.tray.dial;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerAddressRefused;
import io.github.rmansoor.tray.registry.AddressRange;
import io.github.rmansoor.tray.registry.AdvertisedUrlPolicy;
import io.github.rmansoor.tray.registry.WorkerAddressRules;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WorkerDialerTest {

  private HttpServer worker;

  @AfterEach
  void stop() {
    if (worker != null) {
      worker.stop(0);
    }
  }

  private static InetAddress ip(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(e);
    }
  }

  private static WorkerDialer dialer(boolean devMode, List<String> cidrs, AdvertisedUrlPolicy.Resolver resolver) {
    var rules = new WorkerAddressRules(devMode, cidrs.stream().map(AddressRange::parse).toList());
    return new WorkerDialer(rules, resolver, Duration.ofSeconds(2), Duration.ofSeconds(2));
  }

  private static AdvertisedUrlPolicy.Resolver resolvesTo(String... ips) {
    return host -> java.util.Arrays.stream(ips).map(WorkerDialerTest::ip).toArray(InetAddress[]::new);
  }

  @Test
  void aHostThatNowResolvesToLoopbackIsRefusedAtDialTime() {
    // Registered when it pointed at 10.0.4.17; DNS was changed afterwards.
    assertThatThrownBy(() -> dialer(false, List.of(), resolvesTo("127.0.0.1")).target("https://worker-01.internal:8081"))
        .isInstanceOf(WorkerAddressRefused.class)
        .hasMessageContaining("loopback");
  }

  @Test
  void theCloudMetadataAddressIsRefused() {
    assertThatThrownBy(() -> dialer(false, List.of(), resolvesTo("169.254.169.254")).target("http://worker-01.internal"))
        .isInstanceOf(WorkerAddressRefused.class);
  }

  @Test
  void oneBadAddressAmongSeveralRefusesTheName() {
    assertThatThrownBy(() -> dialer(false, List.of(), resolvesTo("10.0.4.17", "127.0.0.1")).target("http://worker-01.internal"))
        .isInstanceOf(WorkerAddressRefused.class);
  }

  @Test
  void aNameThatDoesNotResolveIsRefusedAtDialTime() {
    AdvertisedUrlPolicy.Resolver none = host -> {
      throw new UnknownHostException(host);
    };
    assertThatThrownBy(() -> dialer(false, List.of(), none).target("http://new-pod.tray.svc:8081"))
        .isInstanceOf(WorkerAddressRefused.class)
        .hasMessageContaining("does not resolve");
  }

  @Test
  void anAddressOutsideTheAllowedRangesIsRefused() {
    var dialer = dialer(false, List.of("10.20.0.0/16"), resolvesTo("10.30.0.5"));
    assertThatThrownBy(() -> dialer.target("http://worker-09.internal:8081"))
        .isInstanceOf(WorkerAddressRefused.class)
        .hasMessageContaining("allowed worker address ranges");
    assertThat(dialer(false, List.of("10.20.0.0/16"), resolvesTo("10.20.3.4")).target("http://worker-01.internal:8081").address())
        .isEqualTo(ip("10.20.3.4"));
  }

  @Test
  void theAllowedRangesApplyInDevModeToo() {
    assertThatThrownBy(() -> dialer(true, List.of("10.20.0.0/16"), resolvesTo("127.0.0.1")).target("http://localhost:8081"))
        .isInstanceOf(WorkerAddressRefused.class);
  }

  @Test
  void addressesThatAreNotHttpOrCarryCredentialsAreRefused() {
    var dialer = dialer(false, List.of(), resolvesTo("10.0.4.17"));
    for (String bad : List.of("ftp://worker-01.internal/", "file:///etc/passwd", "http://cluster:cluster@worker-01.internal/", "not a url")) {
      assertThatThrownBy(() -> dialer.target(bad)).as(bad).isInstanceOf(WorkerAddressRefused.class);
    }
  }

  @Test
  void theConnectionUsesTheCheckedAddressEvenIfDnsChangesAfterwards() throws Exception {
    List<String> hostHeaders = new CopyOnWriteArrayList<>();
    worker = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    worker.createContext("/kettle/status/", exchange -> {
      hostHeaders.add(exchange.getRequestHeaders().getFirst("Host"));
      byte[] body = "<serverstatus/>".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    worker.start();
    int port = worker.getAddress().getPort();

    // First answer: the worker (loopback, allowed in dev mode). Any later lookup would go to an unroutable address.
    AtomicInteger lookups = new AtomicInteger();
    AdvertisedUrlPolicy.Resolver rebinding = host ->
        new InetAddress[] {lookups.getAndIncrement() == 0 ? InetAddress.getLoopbackAddress() : ip("10.255.255.1")};
    var dialer = dialer(true, List.of(), rebinding);

    var target = dialer.target("http://worker-01.test:" + port);
    String body = dialer.execute(target, new HttpGet(target.resolve("/kettle/status/?xml=Y")), r -> EntityUtils.toString(r.getEntity()));

    assertThat(body).isEqualTo("<serverstatus/>");
    assertThat(lookups.get()).as("Tray resolved the name once, when it checked it").isEqualTo(1);
    assertThat(hostHeaders).containsExactly("worker-01.test:" + port);
  }

  @Test
  void redirectsAreNotFollowed() throws Exception {
    AtomicInteger elsewhere = new AtomicInteger();
    worker = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    worker.createContext("/kettle/status/", exchange -> {
      exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
      exchange.sendResponseHeaders(302, -1);
      exchange.close();
    });
    worker.createContext("/latest/", exchange -> {
      elsewhere.incrementAndGet();
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    worker.start();
    var dialer = dialer(true, List.of(), host -> new InetAddress[] {InetAddress.getLoopbackAddress()});
    var target = dialer.target("http://worker-01.test:" + worker.getAddress().getPort());

    int status = dialer.execute(target, new HttpGet(target.resolve("/kettle/status/")), r -> r.getCode());

    assertThat(status).isEqualTo(302);
    assertThat(elsewhere.get()).isZero();
  }

  @Test
  void aRequestForAnotherHostIsRefused() {
    var dialer = dialer(false, List.of(), resolvesTo("10.0.4.17"));
    var target = dialer.target("http://worker-01.internal:8081");
    assertThatThrownBy(() -> dialer.execute(target, new HttpGet("http://169.254.169.254/latest/meta-data/"), r -> r.getCode()))
        .isInstanceOf(WorkerAddressRefused.class);
  }
}
