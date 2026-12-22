package io.github.rmansoor.tray.registry;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.junit.jupiter.api.Test;

class AdvertisedUrlPolicyTest {

  private static AdvertisedUrlPolicy resolvingTo(String ip) {
    return new AdvertisedUrlPolicy(false, host -> new InetAddress[] {InetAddress.getByName(ip)});
  }

  @Test
  void aNameThatResolvesToLoopbackIsRejected() {
    assertThatThrownBy(() -> resolvingTo("127.0.0.53").check("https://sneaky.example:8081"))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("loopback");
  }

  @Test
  void aNameThatResolvesToTheMetadataServiceIsRejected() {
    assertThatThrownBy(() -> resolvingTo("169.254.169.254").check("http://metadata.example"))
        .isInstanceOf(ApiException.class);
  }

  @Test
  void aNormalWorkerAddressIsAccepted() {
    assertThatCode(() -> resolvingTo("10.0.4.17").check("https://worker-01.internal:8081")).doesNotThrowAnyException();
  }

  @Test
  void aNameThatDoesNotResolveYetIsAccepted() {
    var policy = new AdvertisedUrlPolicy(false, host -> { throw new UnknownHostException(host); });
    assertThatCode(() -> policy.check("https://new-pod.tray.svc:8081")).doesNotThrowAnyException();
  }

  @Test
  void devModeAllowsLoopback() {
    var policy = new AdvertisedUrlPolicy(true, host -> new InetAddress[] {InetAddress.getLoopbackAddress()});
    assertThatCode(() -> policy.check("http://localhost:8081")).doesNotThrowAnyException();
    assertThatThrownBy(() -> policy.check("ftp://localhost/")).isInstanceOf(ApiException.class);
  }

  @Test
  void anAddressOutsideTheAllowedRangesIsRejectedAtRegistration() {
    var rules = new WorkerAddressRules(false, List.of(AddressRange.parse("10.20.0.0/16")));
    var outside = new AdvertisedUrlPolicy(rules, host -> new InetAddress[] {InetAddress.getByName("10.30.0.5")});
    assertThatThrownBy(() -> outside.check("https://worker-09.internal:8081"))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("allowed worker address ranges");
    var inside = new AdvertisedUrlPolicy(rules, host -> new InetAddress[] {InetAddress.getByName("10.20.1.9")});
    assertThatCode(() -> inside.check("https://worker-01.internal:8081")).doesNotThrowAnyException();
  }

  @Test
  void aLoopbackAddressNamedInTheAllowedRangesIsAccepted() {
    var rules = new WorkerAddressRules(false, List.of(AddressRange.parse("127.0.0.1/32")));
    var loopback = new AdvertisedUrlPolicy(rules, host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")});
    assertThatCode(() -> loopback.check("http://127.0.0.1:8098")).doesNotThrowAnyException();
    // only that range: another loopback address and the metadata service stay out
    var other = new AdvertisedUrlPolicy(rules, host -> new InetAddress[] {InetAddress.getByName("127.0.0.53")});
    assertThatThrownBy(() -> other.check("http://sneaky.example:8098")).isInstanceOf(ApiException.class);
    var everything = new WorkerAddressRules(false, List.of(AddressRange.parse("0.0.0.0/0")));
    var metadata = new AdvertisedUrlPolicy(everything, host -> new InetAddress[] {InetAddress.getByName("169.254.169.254")});
    assertThatThrownBy(() -> metadata.check("http://metadata.example")).isInstanceOf(ApiException.class);
    var wideLoopback = new AdvertisedUrlPolicy(everything, host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")});
    assertThatThrownBy(() -> wideLoopback.check("http://127.0.0.1:8098")).isInstanceOf(ApiException.class);
  }

  @Test
  void aWorkerCannotRegisterTrayItself() {
    var rules = new WorkerAddressRules(false, List.of(AddressRange.parse("127.0.0.0/8")));
    var policy = new AdvertisedUrlPolicy(rules, host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")}, () -> 8099);
    assertThatThrownBy(() -> policy.check("http://127.0.0.1:8099"))
        .isInstanceOf(ApiException.class).hasMessageContaining("Tray itself");
    assertThatCode(() -> policy.check("http://127.0.0.1:8098")).doesNotThrowAnyException();
    // dev mode allows loopback, but not Tray's own port either; nor the default port when Tray listens there
    var dev = new AdvertisedUrlPolicy(new WorkerAddressRules(true, List.of()),
        host -> new InetAddress[] {InetAddress.getLoopbackAddress()}, () -> 80);
    assertThatThrownBy(() -> dev.check("http://127.0.0.1")).isInstanceOf(ApiException.class);
  }

  @Test
  void aMulticastAddressIsRejected() {
    assertThatThrownBy(() -> resolvingTo("224.0.0.251").check("http://mdns.example:8081")).isInstanceOf(ApiException.class);
  }
}
