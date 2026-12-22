package io.github.rmansoor.tray.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.config.ServerRunProperties;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

/** When Spring rewrites the caller from forwarded headers, nothing about the caller can be believed. */
class PrivateLinkTest {

  private static boolean https(MockEnvironment env) {
    MockHttpServletRequest r = new MockHttpServletRequest();
    r.setSecure(true);
    return new PrivateLink(new ServerRunProperties(Map.of(), Duration.ofMinutes(15), List.of()), env).of(r);
  }

  /** Every call through a proxy on this machine comes from loopback. */
  @Test
  void aProxyOnThisMachineThatDoesntSayHttpsIsntLocal() {
    PrivateLink link = new PrivateLink(new ServerRunProperties(Map.of(), Duration.ofMinutes(15), List.of("127.0.0.1")),
        new MockEnvironment());
    assertThat(link.of(new MockHttpServletRequest())).as("a local caller").isTrue();
    for (String header : List.of("Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Real-IP", "Via")) {
      MockHttpServletRequest r = new MockHttpServletRequest();
      r.addHeader(header, "x");
      assertThat(link.of(r)).as(header).isFalse();
      r.addHeader("X-Forwarded-Proto", "https");
      assertThat(link.of(r)).as(header + " from the named proxy, over https").isTrue();
    }
  }

  @Test
  void withSpringsForwardedHeadersNoLinkCounts() {
    assertThat(https(new MockEnvironment())).isTrue();
    assertThat(https(new MockEnvironment().withProperty("server.forward-headers-strategy", "none"))).isTrue();
    assertThat(https(new MockEnvironment().withProperty("server.forward-headers-strategy", "native"))).isFalse();
    assertThat(https(new MockEnvironment().withProperty("server.forward-headers-strategy", "framework"))).isFalse();
    // Spring turns it on by itself there.
    assertThat(https(new MockEnvironment().withProperty("spring.main.cloud-platform", "heroku"))).isFalse();
  }
}
