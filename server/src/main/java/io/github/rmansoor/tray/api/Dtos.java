package io.github.rmansoor.tray.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.github.rmansoor.tray.jobs.JobState;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.registry.WorkerState;
import io.github.rmansoor.tray.runs.RunState;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Request and response bodies of the Tray /api/v1 contract (api/openapi.yaml). */
public final class Dtos {

  private Dtos() {}

  public static final String WORKER_ID_PATTERN = "^[A-Za-z0-9][A-Za-z0-9._-]*$";

  /** POST /workers. */
  public record Registration(
      @NotBlank @Size(max = 128) @Pattern(regexp = WORKER_ID_PATTERN) String workerId,
      @NotBlank @Size(max = 255) String name,
      @NotBlank @Size(max = 2048) String advertisedUrl,
      @NotBlank @Size(max = 64) String pdiVersion,
      @Size(max = 64) String javaVersion,
      @Size(max = 255) String os,
      @NotNull @Min(1) Integer cpuCores,
      @Min(0) Long maxHeapBytes,
      @NotNull @Min(1) Integer slots,
      Map<String, String> labels,
      @NotNull Instant startedAt,
      @Size(max = 16) List<@Size(max = 64) String> capabilities,
      @Size(max = 256) List<@Valid @NotNull WorkerPlugin> plugins,
      @Size(max = 2) List<@Valid RunKey> runKeys,
      @Valid RestartNote restart,
      @Valid LastExit lastExit) {

    /** A registration that isn't the first after a restart Tray asked for, without word of how the last process ended. */
    public Registration(String workerId, String name, String advertisedUrl, String pdiVersion, String javaVersion,
        String os, Integer cpuCores, Long maxHeapBytes, Integer slots, Map<String, String> labels, Instant startedAt,
        List<String> capabilities, List<WorkerPlugin> plugins, List<RunKey> runKeys) {
      this(workerId, name, advertisedUrl, pdiVersion, javaVersion, os, cpuCores, maxHeapBytes, slots, labels,
          startedAt, capabilities, plugins, runKeys, null, null);
    }

    /** The registration of a worker that offers no keys for server runs. */
    public Registration(String workerId, String name, String advertisedUrl, String pdiVersion, String javaVersion,
        String os, Integer cpuCores, Long maxHeapBytes, Integer slots, Map<String, String> labels, Instant startedAt,
        List<String> capabilities) {
      this(workerId, name, advertisedUrl, pdiVersion, javaVersion, os, cpuCores, maxHeapBytes, slots, labels,
          startedAt, capabilities, null, null, null, null);
    }
  }

  /**
   * How a restart in place went (CWDI-459), sent by the worker in every registration of the process it restarted.
   * {@code runsNotStopped}: runs that ignored the stop and keep going; {@code message} says what to do then.
   */
  public record RestartNote(
      @Size(max = 200) String requestedBy,
      @NotNull Instant at,
      @Min(0) Integer runsNotStopped,
      @Size(max = 300) String message) {}

  /** POST /workers/{id}/restart: the restart was asked for; {@code stopping} runs stop. */
  public record WorkerRestartStarted(String workerId, int stopping) {}

  /** GET /workers/{id}/reachable: whether the worker answers on its address now. */
  public record WorkerReachable(boolean reachable,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean restarting,
      @JsonInclude(JsonInclude.Include.NON_NULL) String why) {}

  /**
   * A restart of the worker (CWDI-459): under way since {@code requestedAt}, or done with a {@code note} to show,
   * such as runs that didn't stop.
   */
  public record WorkerRestartInfo(boolean restarting,
      @JsonInclude(JsonInclude.Include.NON_NULL) String requestedBy,
      @JsonInclude(JsonInclude.Include.NON_NULL) Instant requestedAt,
      @JsonInclude(JsonInclude.Include.NON_NULL) String note,
      @JsonInclude(JsonInclude.Include.NON_NULL) Instant noteAt) {}

  /**
   * How the worker's previous process ended, when it knows (CWDI-451): {@code out_of_memory}, from a marker the JVM
   * wrote as it ran out of memory ({@code -XX:OnOutOfMemoryError}); {@code at} is when.
   */
  public record LastExit(
      @NotBlank @Pattern(regexp = "^out_of_memory$") String reason,
      @NotNull Instant at) {}

  /**
   * A public key of the worker for server runs, as a JWK (RFC 7517). {@code d} is only read to refuse a key that
   * holds its private part.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RunKey(
      @Size(max = 8) String kty,
      @Size(max = 16) String crv,
      @Size(max = 64) String x,
      @Size(max = 64) String y,
      @Size(max = 8) String use,
      @Size(max = 64) String kid,
      @Size(max = 64) String d) {}

  /**
   * Whether Tray may send the worker runs of the Pentaho Server. {@code state}: {@code not_offered} (no keys, or not
   * set to take server runs only), {@code not_secure} (its address isn't https), {@code needs_approval} or
   * {@code approved}. {@code reason} says why in a sentence.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ServerRuns(
      String state,
      String reason,
      String fingerprint,
      String approvedBy,
      Instant approvedAt,
      /** Only in the answer to ending the approval (CWDI-384): its server runs still going, at most {@link #STILL_GOING_MAX}. */
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<StillGoing> stillGoing,
      /** More were going than are listed. */
      Boolean more) {

    public static final int STILL_GOING_MAX = 200;

    public ServerRuns(String state, String reason, String fingerprint, String approvedBy, Instant approvedAt) {
      this(state, reason, fingerprint, approvedBy, approvedAt, null, null);
    }

    public ServerRuns withStillGoing(List<StillGoing> going, boolean more) {
      return new ServerRuns(state, reason, fingerprint, approvedBy, approvedAt, going, more ? Boolean.TRUE : null);
    }
  }

  /**
   * A run of the Pentaho Server still going on a worker when its approval ended (CWDI-384): ending the approval stops no
   * run, so an administrator can stop these with {@code POST /jobs/{jobId}/cancel}. {@code ownerName}: the person who
   * started it. {@code state}: {@code dispatched} or {@code running}; {@code since}: when it got there.
   */
  public record StillGoing(String jobId, String runId, String name, String ownerName, String state, Instant since) {}

  /**
   * A plugin a job needs (CWDI-365), as its submitter read it from the pipeline and the pipelines it calls: the plugin's
   * id and the Kettle ids of the steps and job entries it uses from it. Steps native to Kettle are left out. Tray sends
   * the job only to a worker whose reported plugins (CWDI-364) provide each of them; a plugin with no step and no job
   * entry listed is matched by its id.
   */
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public record JobPlugin(
      @NotBlank @Size(max = 128) @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]*") String id,
      @Size(max = 128) List<@NotBlank @Size(max = 128) String> steps,
      @Size(max = 128) List<@NotBlank @Size(max = 128) String> jobEntries) {}

  /** An administrator approves server runs for the keys whose fingerprint they compared with the worker's log. */
  public record ServerRunsApproval(@NotBlank @Size(max = 64) String fingerprint) {}

  /**
   * One plugin a worker has installed (CWDI-364), sent at registration: Kettle loads plugins only at start, so the list
   * can't change while the worker runs. {@code plugin-manager}: installed by the Plugin Manager, {@code id} and
   * {@code version} as in plugins.yaml; {@code folder}: a plugin folder it didn't install, named by the folder, with
   * the jar's version when it has one. {@code steps} and {@code jobEntries} are the Kettle plugin ids loaded from it.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record WorkerPlugin(
      @NotBlank @Size(max = 128) String id,
      @Size(max = 128) String version,
      @NotBlank @Pattern(regexp = "plugin-manager|folder") String source,
      @Size(max = 255) String folder,
      @Size(max = 128) List<@NotBlank @Size(max = 128) String> steps,
      @Size(max = 128) List<@NotBlank @Size(max = 128) String> jobEntries) {}

  /**
   * Reply to a registration. {@code workerSecret} is present only when Tray issued a new secret: keep it and send
   * it in {@code X-Tray-Worker-Secret} from now on. It is never shown again.
   */
  public record Lease(
      String workerId,
      WorkerState workerState,
      int leaseSeconds,
      int heartbeatSeconds,
      @JsonInclude(JsonInclude.Include.NON_NULL) String workerSecret) {}

  public record Metrics(
      @NotNull @Min(0) Long heapUsedBytes,
      @NotNull @Min(0) Long heapMaxBytes,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Min(0) Long cpuProcessMillis,
      @JsonInclude(JsonInclude.Include.NON_NULL) Double loadAverage,
      @NotNull @Min(0) Integer threadCount,
      @NotNull @Min(0) Long uptimeMs,
      @NotNull @Min(0) Integer slotsInUse) {}

  public record RunDelta(
      @NotBlank String carteId,
      @NotBlank @Pattern(regexp = "job|trans") String kind,
      // CWDI-458: not @NotBlank. A blank name failed the whole heartbeat, and the worker went offline; RunService names it.
      String name,
      @NotBlank String status,
      String error,
      Instant startedAt,
      Instant endedAt,
      String trayJobId,
      RunUsage usage,
      @Size(max = 64) String errorCode) {

    public RunDelta(String carteId, String kind, String name, String status, String error, Instant startedAt,
        Instant endedAt, String trayJobId) {
      this(carteId, kind, name, status, error, startedAt, endedAt, trayJobId, null);
    }

    /** Without an error code (CWDI-444). */
    public RunDelta(String carteId, String kind, String name, String status, String error, Instant startedAt,
        Instant endedAt, String trayJobId, RunUsage usage) {
      this(carteId, kind, name, status, error, startedAt, endedAt, trayJobId, usage, null);
    }
  }

  /**
   * What an ended run used, measured by the worker from the run's own threads (CWDI-368): processor time, and the memory
   * those threads allocated (not the memory the run held at once, which a shared JVM can't tell per run).
   */
  public record RunUsage(Long cpuMs, Long allocatedBytes) {

    /** Not checked when the heartbeat is: a worker must not lose its lease over a figure. Null when unusable. */
    public RunUsage plausible() {
      return cpuMs == null || allocatedBytes == null || cpuMs < 0 || allocatedBytes < 0 ? null : this;
    }
  }

  /** PUT /workers/{id}/heartbeat. */
  /** One step of a worker's metric series (CWDI-176). Load fields are absent when the OS gave no load average. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record MetricPoint(
      Instant at, Double cpuLoadAvg, Double cpuLoadMax, Long heapUsedAvg, Long heapUsedMax, Double slotsInUseAvg,
      Integer slotsInUseMax, Double threadsAvg, Integer threadsMax) {}

  public record MetricSeries(String workerId, String step, List<MetricPoint> points) {}

  public record Heartbeat(
      @NotNull @Min(0) Long seq,
      @NotNull Instant at,
      @NotNull @Valid Metrics metrics,
      @Size(max = 500) List<@Valid RunDelta> runs,
      @Valid PluginSyncReport pluginSync) {

    public Heartbeat(Long seq, Instant at, Metrics metrics, List<RunDelta> runs) {
      this(seq, at, metrics, runs, null);
    }
  }

  /**
   * How the worker's plugin update goes (CWDI-366): {@code wantedId} from the heartbeat ack it acts on, its
   * {@code state} (staging, waiting_for_runs, restarting or failed), a message, and the runs it waits for.
   */
  public record PluginSyncReport(
      @NotBlank @Size(max = 64) String wantedId,
      @NotBlank @Pattern(regexp = "staging|waiting_for_runs|restarting|failed") String state,
      @Size(max = 500) String message,
      @Min(0) Integer waitingRuns) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record HeartbeatAck(
      WorkerState workerState,
      WorkerState desiredState,
      int leaseSeconds,
      int heartbeatSeconds,
      long acceptedSeq,
      /** CWDI-366: the plugins this worker is to have, while it differs from its wanted set or is updating. */
      io.github.rmansoor.tray.plugins.PluginSync.Directive plugins) {}

  public record WorkerSnapshot(Instant at, Metrics metrics, int runningCount) {}

  public record Worker(
      String workerId,
      String name,
      String advertisedUrl,
      WorkerState state,
      boolean legacy,
      @JsonInclude(JsonInclude.Include.NON_NULL) String pdiVersion,
      @JsonInclude(JsonInclude.Include.NON_NULL) String javaVersion,
      @JsonInclude(JsonInclude.Include.NON_NULL) String os,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer cpuCores,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long maxHeapBytes,
      int slots,
      Map<String, String> labels,
      List<String> capabilities,
      /** Null when the worker's plugin reported none (older plugins), shown as "not reported". */
      @JsonInclude(JsonInclude.Include.NON_NULL) List<WorkerPlugin> plugins,
      @JsonInclude(JsonInclude.Include.NON_NULL) Instant startedAt,
      Instant registeredAt,
      Instant lastHeartbeatAt,
      Instant leaseExpiresAt,
      int heartbeatSeconds,
      WorkerSnapshot snapshot,
      @JsonInclude(JsonInclude.Include.NON_NULL) String dispatchProblem,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean shuttingDown,
      @JsonInclude(JsonInclude.Include.NON_NULL) WorkerRestInfo resting,
      @JsonInclude(JsonInclude.Include.NON_NULL) ServerRuns serverRuns,
      @JsonInclude(JsonInclude.Include.NON_NULL) WorkerRestartInfo restart) {}

  /**
   * The worker rests after failed runs it caused (CWDI-335): no new runs until {@code until}, unless it is the only
   * worker that can take one.
   */
  public record WorkerRestInfo(Instant until, int failures, String lastFailure) {}

  public record WorkerEvent(Instant at, WorkerState fromState, WorkerState toState, String reason, String actor) {}

  /** GET /workers/{id}: the worker plus its state history, newest first. */
  public record WorkerDetail(@JsonUnwrapped Worker worker, List<WorkerEvent> events) {}

  public record WorkerList(List<Worker> workers) {}

  public record Slots(int inUse, int total) {}

  public record RunTotals(int total, int failed) {}

  /** One run in the history (contract: TrayRun). */
  public record TrayRun(
      String workerId,
      @JsonInclude(JsonInclude.Include.NON_NULL) String workerName,
      String carteId,
      String trayJobId,
      String kind,
      String name,
      RunState state,
      String status,
      String error,
      @JsonInclude(JsonInclude.Include.NON_NULL) String errorCode,
      Instant startedAt,
      Instant endedAt,
      Long durationMs) {}

  /**
   * GET /runs/{workerId}/{carteId}/log: part of a run's log (contract: RunLog). {@code toString} leaves the text out,
   * because Spring logs response bodies that way at DEBUG.
   */
  public record RunLog(String text, int nextLine, boolean truncated, boolean more, boolean running) {
    @Override
    public String toString() {
      return "RunLog[text=<" + text.length() + " characters>, nextLine=" + nextLine + ", truncated=" + truncated
          + ", more=" + more + ", running=" + running + "]";
    }
  }

  /** GET /jobs/{jobId}/log (contract: JobLog). {@code toString} leaves the text out, as for {@link RunLog}. */
  public record JobLog(String source, String text, int next, boolean truncated, boolean more, boolean running) {
    @Override
    public String toString() {
      return "JobLog[source=" + source + ", text=<" + text.length() + " characters>, next=" + next + ", truncated="
          + truncated + ", more=" + more + ", running=" + running + "]";
    }
  }

  /**
   * GET /runs/{workerId}/{carteId}/kept (contract: KeptLog): whether Tray keeps the log of an ended run, until when, and
   * if not, why.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record KeptLog(String state, String reason, Instant keptAt, Instant expiresAt, boolean shortened,
      boolean truncated, boolean details, int retentionDays) {}

  /** An entry that leads into a job's sub-run: its name and copy number. */
  public record RunPart(String name, int copy) {}

  /**
   * GET /runs/{workerId}/{carteId}/details (contract: RunDetails). {@code toString} leaves the content out, because
   * Spring logs response bodies that way at DEBUG and people can type anything into a name or note.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RunDetails(String kind, String state, RunExecution execution, String layoutId, RunLayout layout,
      List<RunStep> steps, List<RunEntry> entries) {
    @Override
    public String toString() {
      return "RunDetails[kind=" + kind + ", state=" + state + ", layoutId=" + layoutId + "]";
    }
  }

  /** Which execution of an entry is shown: the latest. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RunExecution(int number, Instant started, Instant ended) {}

  public record RunLayout(List<RunLayoutNode> nodes, List<RunLayoutHop> hops, List<RunLayoutNote> notes,
      boolean truncated) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RunLayoutNode(String name, int copy, String type, String category, boolean missing, int x, int y,
      Integer copies) {}

  public record RunLayoutHop(String from, int fromCopy, String to, int toCopy, String kind, boolean enabled) {}

  public record RunLayoutNote(String text, int x, int y, int width, int height) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RunStep(String name, String state, long read, long written, long input, long output, long updated,
      long rejected, long errors, long ms, Long rowsPerSecond) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RunEntry(String name, int copy, int execution, String state, Instant started, Instant ended, Long ms,
      Boolean result, Long errors, boolean opens) {}

  /** POST /runs/{workerId}/{carteId}/stop, pause or resume (contract: RunControl). */
  public record RunControl(boolean applied, String state, boolean jobCancelled) {}

  /** GET /runs: one page, newest first. */
  public record RunPage(List<TrayRun> runs, String nextCursor) {}

  /** GET /environment. */
  public record Environment(
      Instant at,
      Map<WorkerState, Integer> workers,
      Slots slots,
      int queueDepth,
      RunTotals runs24h,
      Long oldestHeartbeatAgeSeconds,
      boolean approvalRequired) {}

  /** Where a job's .ktr / .kjb comes from: a file or URL the worker can read, or a PDI repository path. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  /**
   * @param id the repository's stable id for the file, when it has one (CWDI-333): Tray keys the pipeline's run history
   *     by it, so a rename or a move keeps the history. Tray doesn't send it to the worker.
   */
  public record JobSource(
      @NotBlank @Pattern(regexp = "file|repository|server") String type,
      @NotBlank @Size(max = 1024) String path,
      @Size(max = 255) String repository,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Size(max = 255) String id,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Pattern(regexp = "\\d{1,3}\\.\\d{1,3}") String kettle) {

    public JobSource(String type, String path, String repository) {
      this(type, path, repository, null, null);
    }

    public JobSource(String type, String path, String repository, String id) {
      this(type, path, repository, id, null);
    }

    /** A pipeline of the Pentaho Server, for workers with this Kettle line. */
    public static JobSource server(String path, String kettle) {
      return new JobSource("server", path, null, null, kettle);
    }
  }

  /**
   * What Tray expects of a job, from its pipeline's last runs (CWDI-333). Time is measured: the median and the 90th
   * percentile of the runs that finished. Memory is an estimate ({@code basis} "estimate") from the worker's figures
   * while the runs ran, shared among the runs it held; null until {@code usageBasedOnRuns} reaches 3. Processor time
   * comes from the worker when it reports each run's own (CWDI-368), else it is estimated the same way;
   * {@code cpuBasis} says which. {@code allocatedBytes} is only ever measured.
   */
  public record Expected(
      long durationMs,
      long p90DurationMs,
      int basedOnRuns,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long heapBytes,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long cpuMs,
      int usageBasedOnRuns,
      String basis,
      int cpuBasedOnRuns,
      @JsonInclude(JsonInclude.Include.NON_NULL) String cpuBasis,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long allocatedBytes,
      int allocatedBasedOnRuns) {}

  /**
   * POST /rows (CWDI-332): run a transformation on a worker and read one step's rows. The source, parameters,
   * variables and labels are checked as for a job (SubmissionRules). The limits can be lower than Tray's settings
   * (tray.rows.*), not higher; left out, they are Tray's settings.
   */
  public record RowsRequest(
      @NotNull @Valid JobSource source,
      @NotBlank @Size(max = 255) String step,
      Map<String, String> parameters,
      Map<String, String> variables,
      Map<String, String> requiredLabels,
      Map<String, String> preferredLabels,
      @Min(1) Long maxRows,
      @Min(1) Long maxBytes,
      @Min(1) Integer maxSeconds,
      @Pattern(regexp = "ndjson|arrow") String format,
      @Valid ScanSpec scan,
      @JsonInclude(JsonInclude.Include.NON_NULL)
      @Pattern(regexp = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}") String runId,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Size(max = 255) String requestedBy) {

    /**
     * A scan, or plain rows, from a file or repository source. A scan run of the Pentaho Server (CWDI-513) also sends
     * {@code runId} and {@code requestedBy}, with a {@code server} source.
     */
    public RowsRequest(JobSource source, String step, Map<String, String> parameters, Map<String, String> variables,
        Map<String, String> requiredLabels, Map<String, String> preferredLabels, Long maxRows, Long maxBytes,
        Integer maxSeconds, String format, ScanSpec scan) {
      this(source, step, parameters, variables, requiredLabels, preferredLabels, maxRows, maxBytes, maxSeconds, format,
          scan, null, null);
    }

    /** A plain read of rows, as before CWDI-492. */
    public RowsRequest(JobSource source, String step, Map<String, String> parameters, Map<String, String> variables,
        Map<String, String> requiredLabels, Map<String, String> preferredLabels, Long maxRows, Long maxBytes,
        Integer maxSeconds) {
      this(source, step, parameters, variables, requiredLabels, preferredLabels, maxRows, maxBytes, maxSeconds, null,
          null, null, null);
    }

    public boolean arrow() {
      return "arrow".equals(format);
    }
  }

  /**
   * A data service scan (CWDI-492, design 6.5): the published service the rows are for, the pipeline version it pins,
   * the columns with their declared SQL types, and what the worker may push down to the pipeline's source. Tray checks
   * the shape and passes it on; the worker applies it.
   *
   * @param service  the service, {@code project.name}
   * @param project  the service's project; counts for fair sharing when the caller may act for others
   * @param version  the pipeline version the service pins; on another version the worker runs without push-down
   * @param owner    whom the scan is for (the querying user), when the caller may act for others
   * @param columns  the service columns to send, in order, with their declared types
   * @param pushDown what to apply at the source step, as the data services planner wrote it; null for nothing
   * @param limit    the most rows the query needs; the worker stops there and ends normally
   * @param cutAtRowLimit for a run of the server only (CWDI-517): when the scan reaches its row limit, the end line
   *                 still has the error and {@code stoppedBy} but also {@code "cut": true}, which tells a caller that
   *                 asked for it that the rows up to the limit may be used, with a warning. A caller that didn't ask
   *                 sees the usual failure
   */
  public record ScanSpec(
      @NotBlank @Size(max = 511) String service,
      @Size(max = 255) String project,
      @NotBlank @Size(max = 255) String version,
      @Size(max = 128) String owner,
      @NotNull @Size(min = 1, max = 1000) List<@NotNull @Valid ScanColumn> columns,
      tools.jackson.databind.JsonNode pushDown,
      @Min(1) Long limit,
      Boolean cutAtRowLimit) {}

  /** One service column of a scan and its declared SQL type (the Arrow type the worker must send follows from it). */
  public record ScanColumn(
      @NotBlank @Size(max = 255) String name,
      @NotNull @Pattern(regexp = "VARCHAR|BIGINT|INTEGER|SMALLINT|DOUBLE|DECIMAL|DATE|TIME|TIMESTAMP"
          + "|TIMESTAMP_WITH_TIME_ZONE|BOOLEAN|VARBINARY") String type,
      @Min(0) @Max(1000) Integer precision,
      @Min(0) @Max(1000) Integer scale,
      Boolean nullable) {}

  /** POST /jobs. Parameter and variable names are checked in JobService (pattern, count, value length). */
  public record JobSubmission(
      @NotNull @Pattern(regexp = "job|trans") String kind,
      @NotNull @Valid JobSource source,
      @Size(max = 255) String name,
      Map<String, String> parameters,
      Map<String, String> variables,
      Map<String, String> requiredLabels,
      @Min(0) @Max(9) Integer priority,
      @Min(1) @Max(604_800) Integer timeoutSeconds,
      @Min(1) @Max(5) Integer maxAttempts,
      Map<String, String> preferredLabels,
      @Size(max = 128) String owner,
      @Size(max = 255) String project,
      @Pattern(regexp = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}") String runId,
      Boolean needsAllSteps,
      @Size(max = 255) String requestedBy,
      @Pattern(regexp = "[A-Z][A-Z_]{0,31}") String origin,
      Boolean preview,
      @Size(max = 64) List<@NotNull @Valid JobPlugin> plugins,
      @Min(0) @Max(1_048_576) Integer memoryLimitMb,
      Boolean longRun) {

    /** Not tagged as a long run (CWDI-652). */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts, Map<String, String> preferredLabels, String owner, String project, String runId,
        Boolean needsAllSteps, String requestedBy, String origin, Boolean preview, List<JobPlugin> plugins,
        Integer memoryLimitMb) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts,
          preferredLabels, owner, project, runId, needsAllSteps, requestedBy, origin, preview, plugins, memoryLimitMb,
          null);
    }

    /** Without a memory limit (CWDI-444). */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts, Map<String, String> preferredLabels, String owner, String project, String runId,
        Boolean needsAllSteps, String requestedBy, String origin, Boolean preview, List<JobPlugin> plugins) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts,
          preferredLabels, owner, project, runId, needsAllSteps, requestedBy, origin, preview, plugins, null, null);
    }

    /** Without plugins (CWDI-365). */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts, Map<String, String> preferredLabels, String owner, String project, String runId,
        Boolean needsAllSteps, String requestedBy, String origin, Boolean preview) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts,
          preferredLabels, owner, project, runId, needsAllSteps, requestedBy, origin, preview, null);
    }

    /** Without preview (CWDI-329). */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts, Map<String, String> preferredLabels, String owner, String project, String runId,
        Boolean needsAllSteps, String requestedBy, String origin) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts,
          preferredLabels, owner, project, runId, needsAllSteps, requestedBy, origin, null);
    }

    /** Without the parts of a run of the Pentaho Server. */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts, Map<String, String> preferredLabels, String owner, String project) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts,
          preferredLabels, owner, project, null, null, null, null);
    }

    /** Without owner and project (CWDI-334). */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts, Map<String, String> preferredLabels) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts,
          preferredLabels, null, null);
    }

    /** Without preferred labels (CWDI-335). */
    public JobSubmission(String kind, JobSource source, String name, Map<String, String> parameters,
        Map<String, String> variables, Map<String, String> requiredLabels, Integer priority, Integer timeoutSeconds,
        Integer maxAttempts) {
      this(kind, source, name, parameters, variables, requiredLabels, priority, timeoutSeconds, maxAttempts, null);
    }
  }

  /** A job as the API shows it: parameter and variable values are never returned, only their names. */
  public record Job(
      String jobId,
      JobState state,
      String kind,
      String name,
      JobSource source,
      List<String> parameterNames,
      List<String> variableNames,
      Map<String, String> requiredLabels,
      int priority,
      Integer timeoutSeconds,
      int maxAttempts,
      int attempts,
      Instant submittedAt,
      String submittedBy,
      String workerId,
      String carteId,
      Instant dispatchedAt,
      Instant startedAt,
      Instant endedAt,
      String placement,
      String error,
      @JsonInclude(JsonInclude.Include.NON_NULL) String errorCode,
      @JsonInclude(JsonInclude.Include.NON_NULL) Expected expected,
      @JsonInclude(JsonInclude.Include.NON_NULL) ExpectedWait expectedWait,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> preferredLabels,
      String owner,
      @JsonInclude(JsonInclude.Include.NON_NULL) String project,
      @JsonInclude(JsonInclude.Include.NON_NULL) String waitingCode,
      @JsonInclude(JsonInclude.Include.NON_NULL) String runId,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean needsAllSteps,
      @JsonInclude(JsonInclude.Include.NON_NULL) String requestedBy,
      @JsonInclude(JsonInclude.Include.NON_NULL) String origin,
      @JsonInclude(JsonInclude.Include.NON_NULL) Assignment assignment,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean preview,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<JobPlugin> plugins,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> missingPlugins,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean longRun) {}

  /** Who has a server run now; only for its submitter. {@code attempt} is the job's dispatch number. */
  public record Assignment(String workerId, int attempt, RunKey encryptionKey, RunKey signingKey) {}

  /**
   * How long a queued job will probably wait for a worker (CWDI-336): a range, never a promise. {@code maxMs} is null
   * when the high end is open, because runs or jobs ahead of it ({@code unknownAhead}) have no history yet.
   */
  public record ExpectedWait(long minMs, Long maxMs, int unknownAhead, String basis) {}

  public record JobList(List<Job> jobs) {}

  /** One time Tray sent the job to a worker (CWDI-190). {@code counted} is false for a refusal. */
  public record JobAttempt(
      int attempt,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer dispatch,
      boolean counted,
      String workerId,
      String carteId,
      Instant dispatchedAt,
      Instant startedAt,
      Instant endedAt,
      String outcome,
      String error,
      @JsonInclude(JsonInclude.Include.NON_NULL) String errorCode) {}

  public record JobAttempts(List<JobAttempt> attempts) {}

  /** GET /jobs/{id}/placement: where a queued job would run now (CWDI-188). */
  public record PlacementPreview(
      String jobId, String workerId, String reason, List<PlacementDecision.Candidate> candidates) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ErrorBody(String error, String message) {}

  // ---- CWDI-209: run event relay ----

  /**
   * One event in a push batch from a worker. The worker assigns {@code seq} within its own run; Tray re-sequences
   * when it stores. {@code kind} is one of {@code status}, {@code metrics}, {@code log}, {@code error}, {@code end}.
   * Workers never send {@code rows}.
   */
  public record PushedEvent(
      @NotBlank @Pattern(regexp = "status|metrics|log|error|end|logline") String kind,
      @NotNull @Min(0) Long at,
      Map<String, Object> source,
      @Size(max = 50) Map<String, Object> data) {}

  /** POST /api/v1/runs/{runId}/events — a batch from a worker. */
  public record EventBatch(
      @NotBlank String workerId,
      @NotBlank String carteId,
      @NotNull @Size(min = 1, max = 500) List<@Valid PushedEvent> events) {}
}
