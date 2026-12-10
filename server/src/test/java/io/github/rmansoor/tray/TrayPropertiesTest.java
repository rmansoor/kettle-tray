package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rmansoor.tray.config.TrayProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

class TrayPropertiesTest {

  private static TrayProperties props(String registration, String admin) {
    return new TrayProperties(registration, admin, 15, 60, 3, false, false, Duration.ofDays(90));
  }

  @Test
  void identicalTokensAreRefused() {
    assertThatThrownBy(() -> props("same-token-0123456789", "same-token-0123456789"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be different");
  }

  @Test
  void distinctTokensAreAccepted() {
    assertThatCode(() -> props("worker-token-0123456789", "admin-token-0123456789")).doesNotThrowAnyException();
  }

  @Test
  void trayDoesNotStartWithIdenticalTokens() {
    Throwable failure = null;
    // Command-line arguments, not default properties: application.properties would override those, and the
    // test would then run against the on-disk database.
    try (var ctx = new SpringApplicationBuilder(TrayServerApplication.class)
        .run(
            "--spring.datasource.url=jdbc:h2:mem:tray-same-token;DB_CLOSE_DELAY=-1",
            "--server.port=0",
            "--tray.reaper.enabled=false",
            "--tray.registration-token=same-token-0123456789",
            "--tray.admin-token=same-token-0123456789")) {
      // started: that's the bug
    } catch (Exception e) {
      failure = e;
    }
    assertThat(failure).as("Tray must refuse to start").isNotNull();
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    assertThat(root).hasMessageContaining("must be different");
  }
}
