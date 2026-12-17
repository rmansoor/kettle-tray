package io.github.rmansoor.tray.runs;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Keeping the logs of ended runs (CWDI-250). Nothing is kept without a key. A key that can't be used doesn't stop
 * Tray: it keeps no logs then, and the page says why.
 *
 * @param key           32 random bytes in Base64, e.g. from {@code openssl rand -base64 32}; encrypts what is kept
 * @param keyFile       instead of {@code key}: a file with that key in its first line and older ones in the next
 * @param oldKeys       keys used before, still able to read what they encrypted
 * @param retentionDays logs are deleted this many days after the run ended, or when the run leaves the history
 *                      ({@code tray.runs.retention-days}), whichever is shorter
 * @param maxSize       the most text kept of one log: its first fifth and its end
 * @param totalSize     the most space all kept logs take, compressed; the oldest are deleted first
 */
@ConfigurationProperties("tray.runs.logs")
public record RunLogProperties(
    @DefaultValue("") String key,
    @DefaultValue("") String keyFile,
    @DefaultValue List<String> oldKeys,
    @DefaultValue("14") int retentionDays,
    @DefaultValue("5MB") DataSize maxSize,
    @DefaultValue("2GB") DataSize totalSize) {

  public RunLogProperties {
    if (retentionDays < 1) {
      throw new IllegalArgumentException("tray.runs.logs.retention-days must be at least 1");
    }
    if (maxSize.toBytes() < 64 * 1024 || maxSize.toMegabytes() > 50) {
      throw new IllegalArgumentException("tray.runs.logs.max-size must be between 64KB and 50MB");
    }
    if (totalSize.toBytes() < maxSize.toBytes()) {
      throw new IllegalArgumentException("tray.runs.logs.total-size must be at least tray.runs.logs.max-size");
    }
  }

  Duration retention(Duration history) {
    Duration logs = Duration.ofDays(retentionDays);
    return logs.compareTo(history) < 0 ? logs : history;
  }

  /** Without the keys, and without the file's name: somebody may have put the key there. */
  @Override
  public String toString() {
    return "RunLogProperties[retentionDays=" + retentionDays + ", maxSize=" + maxSize + ", totalSize=" + totalSize + "]";
  }
}
