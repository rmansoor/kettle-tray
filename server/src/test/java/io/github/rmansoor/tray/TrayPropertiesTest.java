package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rmansoor.tray.config.TrayProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

class TrayPropertiesTest {

  private static TrayProperties props(String registration, String admin) {
    return new TrayProperties(registration, admin, 15, 60, 3, false, false, Duration.ofDays(90), workers(List.of()), "", TrayProperties.Placement.defaults(), null, null, null, null, null);
  }

  private static TrayProperties.Workers workers(List<String> cidrs) {
    return new TrayProperties.Workers(cidrs, Duration.ofSeconds(5), Duration.ofSeconds(30));
  }

  @Test
  void allowedWorkerRangesAreParsedAndABadOneIsRefused() {
    assertThat(workers(List.of(" 10.20.0.0/16 ", "", "fd00:20::/64")).allowedRanges())
        .extracting(Object::toString)
        .containsExactly("10.20.0.0/16", "fd00:20::/64");
    assertThatThrownBy(() -> workers(List.of("10.20.0.0/33"))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> workers(List.of("workers.internal/24"))).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aSubmitTokenMustBeLongAndDifferFromTheOthers() {
    var w = workers(List.of());
    assertThatThrownBy(() -> new TrayProperties("worker-token-0123456789", "admin-token-0123456789", 15, 60, 3, false,
        false, Duration.ofDays(90), w, "short", null, null, null, null, null, null)).hasMessageContaining("at least 16");
    assertThatThrownBy(() -> new TrayProperties("worker-token-0123456789", "admin-token-0123456789", 15, 60, 3, false,
        false, Duration.ofDays(90), w, "admin-token-0123456789", null, null, null, null, null, null)).hasMessageContaining("must differ");
    assertThat(new TrayProperties("worker-token-0123456789", "admin-token-0123456789", 15, 60, 3, false, false,
        Duration.ofDays(90), w, "  ", null, null, null, null, null, null).submitToken()).isEmpty();
  }

  private static TrayProperties withSubmitters(java.util.Map<String, String> submitters) {
    return new TrayProperties("worker-token-0123456789", "admin-token-0123456789", 15, 60, 3, false, false,
        Duration.ofDays(90), workers(List.of()), "submit-token-0123456789", null, null, null, null, submitters, null);
  }

  @Test
  void namedSubmittersNeedAUsableNameAndATokenOfTheirOwn() {
    assertThat(withSubmitters(java.util.Map.of("studio-pipelines", "pipelines-token-0123456789")).submitters())
        .containsEntry("studio-pipelines", "pipelines-token-0123456789");
    assertThat(withSubmitters(null).submitters()).isEmpty();
    for (String name : List.of("admin", "submitter", "Studio", "with space", "", "x".repeat(33))) {
      assertThatThrownBy(() -> withSubmitters(java.util.Map.of(name, "pipelines-token-0123456789")))
          .as(name).hasMessageContaining("isn't a usable name");
    }
    assertThatThrownBy(() -> withSubmitters(java.util.Map.of("pipelines", "short"))).hasMessageContaining("at least 16");
    for (String reused : List.of("worker-token-0123456789", "admin-token-0123456789", "submit-token-0123456789")) {
      assertThatThrownBy(() -> withSubmitters(java.util.Map.of("pipelines", reused))).hasMessageContaining("must differ");
    }
    assertThatThrownBy(() -> withSubmitters(java.util.Map.of("a", "shared-token-0123456789", "b", "shared-token-0123456789")))
        .hasMessageContaining("must differ");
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
