package io.github.rmansoor.tray.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * CWDI-451. {@code attributionWindow}: how long after a worker ran out of memory the runs Tray lost from it are taken
 * to have been lost to that (Tray notices a worker is gone some time after it stopped).
 */
@ConfigurationProperties("tray.oom")
public record OomProperties(@DefaultValue("2m") Duration attributionWindow) {}
