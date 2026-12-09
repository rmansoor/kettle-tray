package io.github.rmansoor.tray.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ClockConfig {

  /** Injected everywhere Tray reads the time, so tests can move it. */
  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }
}
