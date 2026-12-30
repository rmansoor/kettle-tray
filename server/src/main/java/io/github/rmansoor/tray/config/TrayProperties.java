package io.github.rmansoor.tray.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import io.github.rmansoor.tray.registry.AddressRange;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
 * @param approvalRequired new workers wait in PENDING until an admin approves them; when not set, on in production
 *     mode and off in evaluation mode (CWDI-462)
 * @param devMode allows loopback and link-local advertised URLs, for local testing only
 * @param eventRetention how long worker state history is kept
 * @param workers rules for the worker addresses Tray connects to
 * @param submitToken optional bearer token for whatever submits jobs (a scheduler, a pipeline): it can submit, read
 *     and cancel jobs and nothing else. Blank: only the admin token can submit
 * @param placement how much free slots, CPU load and free heap count when Tray picks a worker for a job
 * @param runs how long Tray keeps the run history
 * @param carte the account Tray uses to call workers' Carte (basic auth), e.g. to dispatch jobs
 * @param dispatch how long a dispatched job may go unreported before Tray counts it lost
 * @param submitters named submit tokens (CWDI-209), e.g. {@code tray.submitters.studio-pipelines=<token>}: each name is
 *     recorded as the submitter of the jobs its token queues, and only that submitter (or an admin) may read their
 *     live run events. They can do what the submit token can. The default {@code tray.submit-token} is the submitter
 *     named {@code submitter}
 * @param mode production (the default) or evaluation (CWDI-462); see {@link Mode}
 */
@Validated
@ConfigurationProperties("tray")
public record TrayProperties(
    @NotBlank(message = "must be set (TRAY_REGISTRATION_TOKEN); make one with: openssl rand -base64 32")
    @Size(min = 16, message = "must be at least 16 characters") String registrationToken,
    @NotBlank(message = "must be set (TRAY_ADMIN_TOKEN); make one with: openssl rand -base64 32")
    @Size(min = 16, message = "must be at least 16 characters") String adminToken,
    @DefaultValue("15") @Min(1) int heartbeatSeconds,
    @DefaultValue("60") @Min(1) int leaseSeconds,
    @DefaultValue("3") @Min(1) int staleAfterMissedHeartbeats,
    Boolean approvalRequired,
    @DefaultValue("false") boolean devMode,
    @DefaultValue("90d") Duration eventRetention,
    @DefaultValue Workers workers,
    @DefaultValue("") String submitToken,
    @DefaultValue Placement placement,
    @DefaultValue Runs runs,
    @DefaultValue Carte carte,
    @DefaultValue Dispatch dispatch,
    Map<String, String> submitters,
    @DefaultValue("production") Mode mode) {

  /**
   * How Tray is run (CWDI-462), as {@code tray.mode} or {@code TRAY_MODE}.
   * <ul>
   *   <li>{@code production} (the default): Tray on its own, for other machines. It needs https (or loopback only, or
   *       {@code tray.http.allowed}), strong tokens, and approval of new workers unless that is turned off on purpose;
   *       see {@link StartupSafety}.</li>
   *   <li>{@code evaluation}: the Tray bundled with a Helix server, or a try-out on one machine. It answers on loopback
   *       only and needs no approval; tokens need 16 characters, as before.</li>
   * </ul>
   */
  public enum Mode { PRODUCTION, EVALUATION }

  /** A submitter's name, as recorded in a job's submittedBy (VARCHAR(32)). */
  public static final java.util.regex.Pattern SUBMITTER_NAME = java.util.regex.Pattern.compile("^[a-z0-9][a-z0-9-]{0,31}$");
  /** The name of the default submit token's holder; also the only other value submittedBy took before CWDI-209. */
  public static final String DEFAULT_SUBMITTER = "submitter";

  /**
   * The two tokens must differ. With one shared value, every worker token would be checked as the admin token first
   * and get full admin rights.
   */
  public TrayProperties {
    mode = mode == null ? Mode.PRODUCTION : mode;
    approvalRequired = approvalRequired != null ? approvalRequired : mode == Mode.PRODUCTION;
    if (registrationToken != null && !registrationToken.isBlank() && registrationToken.equals(adminToken)) {
      throw new IllegalArgumentException(
          "tray.registration-token and tray.admin-token must be different; with one value every worker would be an admin");
    }
    placement = placement == null ? Placement.defaults() : placement;
    runs = runs == null ? new Runs(14, false, Runs.LOG_TIMEOUT, Runs.LOST_AFTER, 0) : runs;
    carte = carte == null ? new Carte("", "", false) : carte;
    dispatch = dispatch == null ? new Dispatch(Duration.ofMinutes(2), false, Dispatch.REFUSED_RETRY, 1, 120) : dispatch;
    submitToken = submitToken == null ? "" : submitToken.trim();
    if (!submitToken.isEmpty()) {
      if (submitToken.length() < 16) {
        throw new IllegalArgumentException("tray.submit-token must be at least 16 characters");
      }
      if (submitToken.equals(registrationToken) || submitToken.equals(adminToken)) {
        throw new IllegalArgumentException(
            "tray.submit-token must differ from tray.registration-token and tray.admin-token");
      }
    }
    submitters = checkSubmitters(submitters, registrationToken, adminToken, submitToken);
  }

  /**
   * Named submit tokens: a name of 1-32 lower-case letters, digits and dashes (not {@code admin} or {@code submitter},
   * which mean the admin token and the default submit token), and a token of at least 16 characters that no other
   * token uses. Fails at startup otherwise, rather than letting two callers share an identity.
   */
  private static Map<String, String> checkSubmitters(Map<String, String> submitters, String registrationToken,
      String adminToken, String submitToken) {
    if (submitters == null || submitters.isEmpty()) {
      return Map.of();
    }
    Map<String, String> out = new java.util.TreeMap<>();
    java.util.Set<String> tokens = new java.util.HashSet<>(java.util.Arrays.asList(registrationToken, adminToken, submitToken));
    for (Map.Entry<String, String> e : submitters.entrySet()) {
      String name = e.getKey() == null ? "" : e.getKey().trim();
      String token = e.getValue() == null ? "" : e.getValue().trim();
      if (!SUBMITTER_NAME.matcher(name).matches() || name.equals("admin") || name.equals(DEFAULT_SUBMITTER)) {
        throw new IllegalArgumentException("tray.submitters: '" + name + "' isn't a usable name; use 1-32 lower-case "
            + "letters, digits and dashes, not admin or submitter");
      }
      if (token.length() < 16) {
        throw new IllegalArgumentException("tray.submitters." + name + " must be at least 16 characters");
      }
      if (!tokens.add(token)) {
        throw new IllegalArgumentException("tray.submitters." + name + " must differ from every other Tray token");
      }
      out.put(name, token);
    }
    return java.util.Collections.unmodifiableMap(out);
  }

  /**
   * Worker address rules ({@code tray.workers.*}).
   *
   * @param allowedCidrs when not empty, Tray only connects to workers whose address is in one of these ranges, e.g.
   *     {@code tray.workers.allowed-cidrs=10.20.0.0/16,fd00:20::/64}; checked at registration and at every connection
   * @param connectTimeout how long Tray waits to connect to a worker
   * @param readTimeout how long Tray waits for a worker's answer
   */
  /**
   * Weights of the least-used score (CWDI-188). Each part is 0..1 (1 = idle): the share of slots free, 1 - load
   * per core (capped at 1), the share of heap free. A weight of 0 ignores that part.
   */
  public record Placement(
      @DefaultValue("1.0") double slotsWeight,
      @DefaultValue("0.5") double loadWeight,
      @DefaultValue("0.25") double heapWeight) {

    public Placement {
      if (slotsWeight < 0 || loadWeight < 0 || heapWeight < 0) {
        throw new IllegalArgumentException("tray.placement weights can't be negative");
      }
      if (slotsWeight + loadWeight + heapWeight == 0) {
        throw new IllegalArgumentException("at least one tray.placement weight must be above 0");
      }
    }

    public static Placement defaults() {
      return new Placement(1.0, 0.5, 0.25);
    }
  }

  /**
   * Carte's basic-auth account (the cluster user in Carte's pwd/kettle.pwd). Blank username: no Authorization header.
   *
   * @param allowHttp lets Tray send the account to plugin workers with an {@code http://} address, unencrypted
   *     (CWDI-236); legacy polling has its own setting
   */
  public record Carte(@DefaultValue("") String username, @DefaultValue("") String password,
      @DefaultValue("false") boolean allowHttp) {

    public Carte {
      username = username == null ? "" : username;
      password = password == null ? "" : password;
    }

    @Override
    public String toString() {
      return "Carte[username=" + username + ", password=" + (password.isEmpty() ? "" : "****") + ", allowHttp=" + allowHttp + "]";
    }
  }

  /**
   * @param ackTimeout a job still DISPATCHED this long after Tray sent it, with no run reported by its worker, is
   *     lost (CWDI-190)
   * @param valuesAllowHttp lets parameter and variable values go to workers with an {@code http://} address, unencrypted
   * @param refusedRetry how long a worker that refused a job is left out for it (CWDI-328)
   */
  /**
   * @param previewSlots slots of each worker for runs of the Pentaho Server kept free for previews of its designer
   *     (CWDI-329), so a preview doesn't wait behind long loads. Other runs leave that many slots free; previews may use
   *     any. A worker always keeps at least one slot for other runs; other workers keep all theirs. 0 keeps none.
   * @param previewMaxSeconds the longest a preview may run (CWDI-329): previews go first and aren't held back by fair
   *     sharing, so Tray keeps them short. A preview without a timeout gets this one; one that asks for more is refused.
   */
  public record Dispatch(@DefaultValue("2m") Duration ackTimeout, @DefaultValue("false") boolean valuesAllowHttp,
      @DefaultValue("2m") Duration refusedRetry, @DefaultValue("1") Integer previewSlots,
      @DefaultValue("120") Integer previewMaxSeconds) {

    /** How long a worker that refused a job is left out for it before it is asked again (CWDI-328). */
    public static final Duration REFUSED_RETRY = Duration.ofMinutes(2);

    public Dispatch {
      if (ackTimeout == null || ackTimeout.isNegative() || ackTimeout.isZero()) {
        throw new IllegalArgumentException("tray.dispatch.ack-timeout must be positive");
      }
      refusedRetry = refusedRetry == null ? REFUSED_RETRY : refusedRetry;
      previewSlots = previewSlots == null ? 1 : previewSlots;
      if (previewSlots < 0 || previewSlots > 64) {
        throw new IllegalArgumentException("tray.dispatch.preview-slots must be between 0 and 64");
      }
      previewMaxSeconds = previewMaxSeconds == null ? 120 : previewMaxSeconds;
      if (previewMaxSeconds < 1 || previewMaxSeconds > 3600) {
        throw new IllegalArgumentException("tray.dispatch.preview-max-seconds must be between 1 and 3600");
      }
      if (refusedRetry.isNegative() || refusedRetry.isZero()) {
        throw new IllegalArgumentException("tray.dispatch.refused-retry must be positive");
      }
    }
  }

  /**
   * @param retentionDays runs not updated for this long are deleted (CWDI-175), and their logs with them (CWDI-250);
   *     so are jobs that ended this long ago
   * @param logAllowHttp lets Tray fetch run logs from {@code http://} workers, where they travel unencrypted (CWDI-230)
   * @param logTimeout the most time a worker may take over one log request, up to its last byte; connecting has its own
   *     limit (tray.workers.connect-timeout). Shorter than the 5 s the Pentaho Server proxy waits by default, so the
   *     reason reaches the page
   * @param lostAfter the unfinished runs of a worker that has been offline this long end as lost (CWDI-340)
   * @param memoryLimitMb the memory limit, in MB, of a job that names none (CWDI-444): the worker's memory guard stops
   *     a run whose estimated memory goes over it. 0, the default, is no limit
   */
  public record Runs(@DefaultValue("14") int retentionDays, @DefaultValue("false") boolean logAllowHttp,
      @DefaultValue("4s") Duration logTimeout, @DefaultValue("24h") Duration lostAfter,
      @DefaultValue("0") int memoryLimitMb) {


    static final Duration LOG_TIMEOUT = Duration.ofSeconds(4);
    static final Duration LOST_AFTER = Duration.ofHours(24);

    public Runs {
      logTimeout = logTimeout == null ? LOG_TIMEOUT : logTimeout;
      if (logTimeout.isNegative() || logTimeout.isZero()) {
        throw new IllegalArgumentException("tray.runs.log-timeout must be positive");
      }
      lostAfter = lostAfter == null ? LOST_AFTER : lostAfter;
      if (lostAfter.isNegative() || lostAfter.isZero()) {
        throw new IllegalArgumentException("tray.runs.lost-after must be positive");
      }
      if (retentionDays < 1) {
        throw new IllegalArgumentException("tray.runs.retention-days must be at least 1");
      }
      if (memoryLimitMb < 0) {
        throw new IllegalArgumentException("tray.runs.memory-limit-mb must be 0 (no limit) or more");
      }
    }

    public Duration retention() {
      return Duration.ofDays(retentionDays);
    }
  }

  public record Workers(
      @DefaultValue List<String> allowedCidrs,
      @DefaultValue("5s") Duration connectTimeout,
      @DefaultValue("30s") Duration readTimeout) {

    /** Fails at startup on a range that doesn't parse, rather than silently allowing everything. */
    public Workers {
      allowedCidrs = allowedCidrs == null ? List.of() : allowedCidrs.stream().map(String::trim).filter(c -> !c.isEmpty()).toList();
      allowedCidrs.forEach(AddressRange::parse);
    }

    public List<AddressRange> allowedRanges() {
      return allowedCidrs.stream().map(AddressRange::parse).toList();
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
