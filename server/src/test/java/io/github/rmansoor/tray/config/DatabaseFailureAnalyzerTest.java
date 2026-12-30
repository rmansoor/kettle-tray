package io.github.rmansoor.tray.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;

/** CWDI-463: the database's own message, plainly, with how to fix it; never Spring's chain of bean errors. */
class DatabaseFailureAnalyzerTest {

  private final DatabaseFailureAnalyzer analyzer = new DatabaseFailureAnalyzer();

  private static Throwable wrapped(Throwable cause) {
    return new IllegalStateException("Error creating bean with name 'jdbcClient': " + cause.getMessage(),
        new RuntimeException("Error creating bean with name 'flywayInitializer'", cause));
  }

  @Test
  void aForeignSchemaAsksForAnEmptyDatabase() {
    var a = analyzer.analyze(wrapped(new FlywayException(
        "Found non-empty schema(s) \"public\" but no schema history table. Use baseline()")));
    assertThat(a.getDescription()).contains("already holds tables that aren't Tray's");
    assertThat(a.getAction()).contains("CREATE DATABASE tray OWNER tray");
  }

  @Test
  void aUserWithoutCreateIsToldTheDatabaseLineAndTheGrant() {
    var a = analyzer.analyze(wrapped(new FlywayException("Failed to execute script",
        new SQLException("ERROR: permission denied for schema public"))));
    assertThat(a.getDescription()).isEqualTo("Tray's database user may not create tables: permission denied for schema public.");
    assertThat(a.getAction()).contains("GRANT CREATE ON SCHEMA public TO tray").contains("PostgreSQL 15");
  }

  @Test
  void aWrongPasswordOrMissingDatabaseSaysSoWithoutTheUrl() {
    var a = analyzer.analyze(wrapped(new SQLException("FATAL: password authentication failed for user \"tray\"")));
    assertThat(a.getDescription()).isEqualTo("Tray can't reach its database: password authentication failed for user \"tray\".");
    assertThat(a.getAction()).contains("SPRING_DATASOURCE_PASSWORD");
    assertThat(analyzer.analyze(wrapped(new SQLException("FATAL: database \"tray\" does not exist"))).getDescription())
        .contains("database \"tray\" does not exist");
  }

  @Test
  void otherFailuresAreLeftToSpring() {
    assertThat(analyzer.analyze(new IllegalStateException("something else"))).isNull();
    assertThat(analyzer.analyze(wrapped(new SQLException("ERROR: syntax error at or near")))).isNull();
  }
}
