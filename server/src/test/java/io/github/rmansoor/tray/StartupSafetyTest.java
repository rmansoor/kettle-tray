package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.config.StartupSafetyProbe;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.config.TrayProperties.Mode;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** CWDI-462: what the start-up check refuses and warns about, by mode. */
class StartupSafetyTest {

  private static final String STRONG_REG = "Qm7vX2pLk9sT4wZr8yN3bH6cJ1dF5gA0eRu";
  private static final String STRONG_ADMIN = "zP4kW9mQ2xL7vN1rT8sY3bJ6cH0dF5gA-eU";

  private static TrayProperties props(String reg, String admin, Boolean approval, boolean devMode, String submit,
      Map<String, String> submitters, Mode mode) {
    return new TrayProperties(reg, admin, 15, 60, 3, approval, devMode, Duration.ofDays(90),
        new TrayProperties.Workers(List.of(), Duration.ofSeconds(5), Duration.ofSeconds(30)), submit, null, null, null,
        null, submitters, mode);
  }

  private static TrayProperties production() {
    return props(STRONG_REG, STRONG_ADMIN, null, false, "", null, Mode.PRODUCTION);
  }

  private static final String PG = "jdbc:postgresql://db.internal:5432/tray";

  /** The settings, with a PostgreSQL database unless one is given (CWDI-463: production needs it). */
  private static Map<String, String> settings(String... kv) {
    Map<String, String> m = new HashMap<>();
    m.put("spring.datasource.url", PG);
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  @Test
  void approvalFollowsTheModeUnlessSet() {
    assertThat(production().approvalRequired()).isTrue();
    assertThat(props(STRONG_REG, STRONG_ADMIN, null, false, "", null, Mode.EVALUATION).approvalRequired()).isFalse();
    assertThat(props(STRONG_REG, STRONG_ADMIN, false, false, "", null, Mode.PRODUCTION).approvalRequired()).isFalse();
    assertThat(props(STRONG_REG, STRONG_ADMIN, true, false, "", null, Mode.EVALUATION).approvalRequired()).isTrue();
    assertThat(props(STRONG_REG, STRONG_ADMIN, null, false, "", null, null).mode()).isEqualTo(Mode.PRODUCTION);
  }

  @Test
  void productionWithHttpsAndStrongTokensStartsAndSaysWhyItIsProduction() {
    var r = StartupSafetyProbe.check(production(), settings("server.ssl.bundle", "tray"));
    assertThat(r.problems()).isEmpty();
    assertThat(r.warnings()).isEmpty();
    assertThat(r.modeLine()).contains("production mode, the default because tray.mode (TRAY_MODE) isn't set")
        .contains("TRAY_MODE=evaluation");
    assertThat(StartupSafetyProbe.check(production(), settings("tray.mode", "production", "server.ssl.key-store", "k.p12"))
        .modeLine()).contains("(tray.mode=production)").doesNotContain("the default");
  }

  @Test
  void productionOverHttpNeedsLoopbackOrAWarnedOptIn() {
    var open = StartupSafetyProbe.check(production(), settings());
    assertThat(open.problems()).singleElement().asString().contains("https is off")
        .contains("every address (server.address isn't set)").contains("tray.http.allowed=true");

    assertThat(StartupSafetyProbe.check(production(), settings("server.address", "0.0.0.0")).problems())
        .singleElement().asString().contains("0.0.0.0");
    assertThat(StartupSafetyProbe.check(production(), settings("server.address", "127.0.0.1")).problems()).isEmpty();
    assertThat(StartupSafetyProbe.check(production(), settings("server.address", "::1")).problems()).isEmpty();

    var allowed = StartupSafetyProbe.check(production(), settings("tray.http.allowed", "true"));
    assertThat(allowed.problems()).isEmpty();
    assertThat(allowed.warnings()).singleElement().asString().contains("plain http").contains("unencrypted");

    assertThat(StartupSafetyProbe.check(production(),
        settings("server.ssl.bundle", "tray", "server.ssl.enabled", "false")).problems()).hasSize(1);
  }

  @Test
  void weakTokensAreNamedWithoutTheirValue() {
    String shortAdmin = "admin-0123456789abc"; // 19 characters
    String placeholder = "ChangeMe-please-0123456789abcdefghijk";
    String fewDifferent = "abababababababababababababababababab";
    var p = props(placeholder, shortAdmin, null, false, fewDifferent, Map.of("studio-pipelines", "x".repeat(10) + STRONG_REG.substring(0, 6)),
        Mode.PRODUCTION);
    var r = StartupSafetyProbe.check(p, settings("server.ssl.bundle", "tray"));
    assertThat(r.problems()).hasSize(4);
    assertThat(r.problems().get(0)).startsWith("TRAY_REGISTRATION_TOKEN (tray.registration-token) looks like a placeholder")
        .contains("\"changeme\"");
    assertThat(r.problems().get(1)).startsWith("TRAY_ADMIN_TOKEN (tray.admin-token) is too short: 19 characters, at least 32");
    assertThat(r.problems().get(2)).startsWith("TRAY_SUBMIT_TOKEN (tray.submit-token) has only 2 different characters");
    assertThat(r.problems().get(3)).startsWith("TRAY_SUBMITTERS_STUDIO_PIPELINES (tray.submitters.studio-pipelines) is too short");
    for (String line : r.problems()) {
      assertThat(line).doesNotContain(shortAdmin).doesNotContain(placeholder).doesNotContain(fewDifferent)
          .contains("openssl rand -base64 32");
    }
  }

  @Test
  void randomTokensPass() {
    java.security.SecureRandom rnd = new java.security.SecureRandom();
    for (int i = 0; i < 200; i++) {
      byte[] b = new byte[32];
      rnd.nextBytes(b);
      assertThat(StartupSafetyProbe.weakness(java.util.Base64.getEncoder().encodeToString(b))).isNull();
      assertThat(StartupSafetyProbe.weakness(java.util.HexFormat.of().formatHex(b))).isNull();
    }
  }

  @Test
  void devModeIsRefusedInProductionAndApprovalOffIsWarned() {
    var r = StartupSafetyProbe.check(props(STRONG_REG, STRONG_ADMIN, false, true, "", null, Mode.PRODUCTION),
        settings("server.address", "127.0.0.1"));
    assertThat(r.problems()).singleElement().asString().contains("tray.dev-mode (TRAY_DEV_MODE)");
    assertThat(r.warnings()).singleElement().asString().contains("tray.approval-required (TRAY_APPROVAL_REQUIRED) is false");
  }

  /** CWDI-463 */
  @Test
  void productionNeedsPostgresqlAndNoModeTakesAnotherDatabase() {
    var h2 = StartupSafetyProbe.check(production(), settings("server.address", "127.0.0.1",
        "spring.datasource.url", "jdbc:h2:file:./data/tray"));
    assertThat(h2.problems()).singleElement().asString().contains("H2, which is for evaluation only")
        .contains("SPRING_DATASOURCE_URL=jdbc:postgresql://").doesNotContain("./data/tray");
    Map<String, String> none = settings("server.address", "127.0.0.1");
    none.remove("spring.datasource.url");
    assertThat(StartupSafetyProbe.check(production(), none).problems()).singleElement().asString().contains("H2");

    String secretUrl = "jdbc:mysql://db.internal/tray?user=tray&password=hunter2-secret";
    var mysql = StartupSafetyProbe.check(production(), settings("server.address", "127.0.0.1",
        "spring.datasource.url", secretUrl));
    assertThat(mysql.problems()).singleElement().asString().contains("names a database Tray can't use")
        .doesNotContain("hunter2").doesNotContain("db.internal");

    var eval = props("test-registration-token", "test-admin-token-123456", null, false, "", null, Mode.EVALUATION);
    assertThat(StartupSafetyProbe.check(eval, settings("tray.mode", "evaluation", "server.address", "127.0.0.1",
        "spring.datasource.url", "jdbc:h2:mem:t")).problems()).isEmpty();
    assertThat(StartupSafetyProbe.check(eval, settings("tray.mode", "evaluation", "server.address", "127.0.0.1"))
        .problems()).isEmpty();
    assertThat(StartupSafetyProbe.check(eval, settings("tray.mode", "evaluation", "server.address", "127.0.0.1",
        "spring.datasource.url", secretUrl)).problems()).hasSize(1);
  }

  @Test
  void evaluationAnswersOnLoopbackOnlyAndKeepsShortTokens() {
    var eval = props("test-registration-token", "test-admin-token-123456", null, true, "", null, Mode.EVALUATION);
    var ok = StartupSafetyProbe.check(eval, settings("tray.mode", "evaluation", "server.address", "127.0.0.1"));
    assertThat(ok.problems()).isEmpty();
    assertThat(ok.warnings()).isEmpty();
    assertThat(ok.modeLine()).contains("evaluation mode");

    assertThat(StartupSafetyProbe.check(eval, settings("tray.mode", "evaluation")).problems()).singleElement().asString()
        .contains("this machine only").contains("server.address=127.0.0.1");
    assertThat(StartupSafetyProbe.check(eval, settings("tray.mode", "evaluation", "server.address", "10.0.0.5"))
        .problems()).singleElement().asString().contains("10.0.0.5");
  }
}
