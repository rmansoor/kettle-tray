package io.github.rmansoor.tray.registry;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ServerRunApprovalsSecureTest {

  @Test
  void httpsOrTheSameMachineOnly() {
    assertThat(ServerRunApprovals.secure("https://w1.example.com:8443")).isTrue();
    assertThat(ServerRunApprovals.secure("http://127.0.0.1:8081")).isTrue();
    assertThat(ServerRunApprovals.secure("http://localhost:8081")).isTrue();
    assertThat(ServerRunApprovals.secure("http://[::1]:8081")).isTrue();
    assertThat(ServerRunApprovals.secure("http://w1.example.com:8081")).isFalse();
    assertThat(ServerRunApprovals.secure("http://10.0.0.5:8081")).isFalse();
    assertThat(ServerRunApprovals.secure("http://127.0.0.1.nip.io:8081")).as("a name, not an address").isFalse();
    assertThat(ServerRunApprovals.secure("not a url")).isFalse();
  }
}
