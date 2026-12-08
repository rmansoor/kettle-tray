package io.github.rmansoor.tray.registry;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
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
}
