package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ValueTransportTest {

  @ParameterizedTest
  @ValueSource(strings = {"https://worker.internal:8081", "HTTPS://10.0.0.5", "http://127.0.0.1:8081", "http://127.8.9.1",
      "http://localhost:8081", "http://LOCALHOST", "http://worker.localhost:8081", "http://[::1]:8081"})
  void httpsAndThisMachineMayGetValues(String url) {
    assertThat(ValueTransport.isPrivate(url)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://worker.internal:8081", "http://10.0.0.5:8081", "http://127.0.0.1.example.org",
      "http://localhost.example.org", "http://127-0-0-1.example.org", "http://[fd00::5]:8081", "http://0.0.0.0:8081",
      "http://127.0.0.1@example.org", "http://127.0.0.999", "ftp://10.0.0.5", "no address", ""})
  void anyOtherAddressMayNot(String url) {
    assertThat(ValueTransport.isPrivate(url)).isFalse();
  }
}
