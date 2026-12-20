package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos;
import io.github.rmansoor.tray.registry.ServerRunApprovals;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Which workers may run a pipeline of the Pentaho Server: approved ones with the server's Kettle line. */
@Component
public class ServerRuns {

  /** The source type of such a job. */
  public static final String SOURCE = "server";
  /** The worker can take the job once an administrator approves it, so the job waits. */
  static final String NEEDS_APPROVAL = "needs an administrator's approval for runs of the Pentaho Server";
  /** The worker couldn't reach the server for this job; it is asked again after a pause. */
  static final String PAUSED = "couldn't reach the Pentaho Server and is asked again soon";
  private static final Pattern LINE = Pattern.compile("^(\\d{1,3}\\.\\d{1,3})(\\D.*)?$");

  private final ServerRunApprovals approvals;

  public ServerRuns(ServerRunApprovals approvals) {
    this.approvals = approvals;
  }

  /** Why this worker can't get a run of the Pentaho Server, or null when it can. */
  public String problem(WorkerRow w, String kettle) {
    if (!kettle.equals(line(w.pdiVersion()))) {
      return "has Kettle " + w.pdiVersion() + ", and this run needs " + kettle;
    }
    Dtos.ServerRuns now = approvals.describe(w);
    return switch (now.state()) {
      case ServerRunApprovals.APPROVED -> null;
      case ServerRunApprovals.NEEDS_APPROVAL -> NEEDS_APPROVAL;
      case ServerRunApprovals.NOT_SECURE -> "has an http:// address, so it gets no runs of the Pentaho Server";
      default -> "takes no runs of the Pentaho Server";
    };
  }

  /** "11.1.0.0-277" -> "11.1"; null when it isn't a version. */
  static String line(String pdiVersion) {
    Matcher m = LINE.matcher(pdiVersion == null ? "" : pdiVersion);
    return m.matches() ? m.group(1) : null;
  }
}
