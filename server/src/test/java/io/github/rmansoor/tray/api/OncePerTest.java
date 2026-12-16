package io.github.rmansoor.tray.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class OncePerTest {

  private Instant now = Instant.parse("2026-12-16T10:00:00Z");

  private final Clock clock = new Clock() {
    @Override public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override public Instant instant() {
      return now;
    }
  };

  @Test
  void newTheFirstTimeAndAgainAfterTheTimeHoweverOftenItIsAsked() {
    OncePer o = new OncePer(Duration.ofMinutes(10), clock, 10);
    assertThat(o.isNew("a")).isTrue();
    for (int i = 0; i < 119; i++) {
      now = now.plusSeconds(5);
      assertThat(o.isNew("a")).isFalse();
    }
    assertThat(o.isNew("b")).isTrue();
    now = now.plusSeconds(5);
    assertThat(o.isNew("a")).isTrue();
    assertThat(o.isNew("a")).isFalse();
  }

  @Test
  void forgettingTheOldestOnlyMeansAnExtraLine() {
    OncePer o = new OncePer(Duration.ofMinutes(10), clock, 2);
    o.isNew("a");
    o.isNew("b");
    o.isNew("c");
    assertThat(o.isNew("c")).isFalse();
    assertThat(o.isNew("a")).isTrue();
  }
}
