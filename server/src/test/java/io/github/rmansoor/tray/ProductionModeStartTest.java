package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.config.TrayProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

/**
 * CWDI-462: Tray started as an administrator would start it, without the test profile: production mode by default.
 * Command-line arguments, not default properties, so application.properties can't point it at the on-disk database.
 */
class ProductionModeStartTest {

  private static final String REG = "Qm7vX2pLk9sT4wZr8yN3bH6cJ1dF5gA0eRu";
  private static final String ADMIN = "zP4kW9mQ2xL7vN1rT8sY3bJ6cH0dF5gA-eU";

  /**
   * Production needs PostgreSQL (CWDI-463), so this runs where the suite has one: CI's PostgreSQL leg passes it as
   * -Dspring.datasource.url (and username/password), which these arguments leave as they are.
   */
  @Test
  void strongTokensOnLoopbackStartInProductionModeWithApproval() {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        System.getProperty("spring.datasource.url", "").startsWith("jdbc:postgresql:"), "needs PostgreSQL");
    try (var ctx = new SpringApplicationBuilder(TrayServerApplication.class).run(
        "--server.port=0", "--server.address=127.0.0.1", "--tray.reaper.enabled=false",
        "--tray.registration-token=" + REG, "--tray.admin-token=" + ADMIN)) {
      TrayProperties p = ctx.getBean(TrayProperties.class);
      assertThat(p.mode()).isEqualTo(TrayProperties.Mode.PRODUCTION);
      assertThat(p.approvalRequired()).isTrue();
      assertThat(((WebServerApplicationContext) ctx).getWebServer().getPort()).isPositive();
    }
  }

  @Test
  void weakSettingsAreRefusedBeforeTrayAnswersAndAllNamed() {
    Throwable failure = null;
    try (var ctx = new SpringApplicationBuilder(TrayServerApplication.class).run(
        "--spring.datasource.url=jdbc:h2:mem:tray-prod-weak;DB_CLOSE_DELAY=-1",
        "--server.port=0", "--tray.reaper.enabled=false",
        "--tray.registration-token=" + REG, "--tray.admin-token=admin-0123456789abc", "--tray.dev-mode=true")) {
      // started: that's the bug
    } catch (Exception e) {
      failure = e;
    }
    assertThat(failure).as("Tray must refuse to start").isNotNull();
    Throwable root = failure;
    while (!(root instanceof io.github.rmansoor.tray.config.StartupSafety.UnsafeSettingsException) && root.getCause() != null) {
      root = root.getCause();
    }
    assertThat(root).isInstanceOf(io.github.rmansoor.tray.config.StartupSafety.UnsafeSettingsException.class);
    assertThat(root.getMessage()).contains("TRAY_ADMIN_TOKEN (tray.admin-token) is too short")
        .contains("tray.dev-mode (TRAY_DEV_MODE)").contains("https is off").contains("H2, which is for evaluation only")
        .doesNotContain("admin-0123456789abc").doesNotContain(REG);
  }
}
