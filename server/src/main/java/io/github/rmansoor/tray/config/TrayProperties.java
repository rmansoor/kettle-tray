package io.github.rmansoor.tray.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Tray settings, bound from {@code tray.*} (or {@code TRAY_*} environment variables).
 *
 * @param registrationToken bearer token Carte workers present; one per environment
 * @param adminToken bearer token the Pentaho Server proxy presents for read and admin calls
 * @param heartbeatSeconds interval granted to workers in every lease and heartbeat reply
 * @param leaseSeconds a worker goes OFFLINE when this long passes without a heartbeat
 * @param staleAfterMissedHeartbeats a worker goes STALE after this many missed heartbeats
 * @param approvalRequired new workers wait in PENDING until an admin approves them
 * @param devMode allows loopback and link-local advertised URLs, for local testing only
 * @param eventRetention how long worker state history is kept
 */
@Validated
@ConfigurationProperties("tray")
public record TrayProperties(
    @NotBlank @Size(min = 16, message = "must be at least 16 characters") String registrationToken,
    @NotBlank @Size(min = 16, message = "must be at least 16 characters") String adminToken,
    @DefaultValue("15") @Min(1) int heartbeatSeconds,
    @DefaultValue("60") @Min(1) int leaseSeconds,
    @DefaultValue("3") @Min(1) int staleAfterMissedHeartbeats,
    @DefaultValue("false") boolean approvalRequired,
    @DefaultValue("false") boolean devMode,
    @DefaultValue("90d") Duration eventRetention) {

  /**
   * The two tokens must differ. With one shared value, every worker token would be checked as the admin token first
   * and get full admin rights.
   */
  public TrayProperties {
    if (registrationToken != null && !registrationToken.isBlank() && registrationToken.equals(adminToken)) {
      throw new IllegalArgumentException(
          "tray.registration-token and tray.admin-token must be different; with one value every worker would be an admin");
    }
  }

  /** A worker that has been silent this long is STALE. */
  public Duration staleAfter() {
    return Duration.ofSeconds((long) heartbeatSeconds * staleAfterMissedHeartbeats);
  }

  public Duration lease() {
    return Duration.ofSeconds(leaseSeconds);
  }
}
