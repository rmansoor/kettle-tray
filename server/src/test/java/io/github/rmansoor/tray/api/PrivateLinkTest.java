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
