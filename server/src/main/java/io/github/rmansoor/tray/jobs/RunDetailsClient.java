package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunDetails;
import io.github.rmansoor.tray.api.Dtos.RunEntry;
import io.github.rmansoor.tray.api.Dtos.RunExecution;
import io.github.rmansoor.tray.api.Dtos.RunLayout;
import io.github.rmansoor.tray.api.Dtos.RunLayoutHop;
import io.github.rmansoor.tray.api.Dtos.RunLayoutNode;
import io.github.rmansoor.tray.api.Dtos.RunLayoutNote;
import io.github.rmansoor.tray.api.Dtos.RunPart;
import io.github.rmansoor.tray.api.Dtos.RunStep;
import io.github.rmansoor.tray.jobs.WorkerRunCall.Question;
import io.github.rmansoor.tray.registry.RegistryService;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * A run's steps or entries, and where they are drawn, from its worker's {@code POST /kettle/trayDetails/} (CWDI-247).
 * See {@link WorkerRunCall}. Only the fields of the contract are passed on, each with the type it must have: a worker
 * that answered more, such as a step's settings, couldn't get it past here.
 */
@Component
public class RunDetailsClient {

  /** The worker sends at most 2,000 steps and 100 notes, and cuts long names. */
  static final int MAX_ANSWER = 4 * 1024 * 1024;
  static final int MAX_LIST = 4000;
  private static final int MAX_STRING = 2000;
  private static final Question DETAILS = new Question("details", "run_details", RegistryService.RUN_DETAILS,
      "/kettle/trayDetails/", "CWDI-247", MAX_ANSWER);
  private static final Set<String> KINDS = Set.of("trans", "job");
  private static final Set<String> STATES = Set.of("waiting", "running", "paused", "finished", "failed", "stopped");
  private static final Set<String> HOPS = Set.of("normal", "error", "success", "failure", "unconditional");

  private final WorkerRunCall worker;

  RunDetailsClient(WorkerRunCall worker) {
    this.worker = worker;
  }

  /**
   * @param path     the entries that lead to a sub-run of a job; empty for the run itself
   * @param layoutId the layout the caller has, or null; it is only sent again when it differs
   */
  public RunDetails read(String workerId, String carteId, List<RunPart> path, String layoutId) {
    Map<String, Object> ask = new LinkedHashMap<>();
    if (!path.isEmpty()) {
      ask.put("path", path);
    }
    if (layoutId != null) {
      ask.put("layoutId", layoutId);
    }
    JsonNode a = worker.ask(DETAILS, workerId, carteId, ask);
    try {
      String kind = one(a, "kind", KINDS);
      boolean job = kind.equals("job");
      return new RunDetails(kind, one(a, "state", STATES),
          absent(a, "execution") ? null : execution(a.path("execution")),
          textOrNull(a, "layoutId"),
          absent(a, "layout") ? null : layout(a.path("layout")),
          job ? null : list(a, "steps", RunDetailsClient::step),
          job ? list(a, "entries", RunDetailsClient::entry) : null);
    } catch (Unusable e) {
      throw DETAILS.unavailable("the answer wasn't a run's details");
    }
  }

  /** Says nothing of what was wrong: that could quote the answer. */
  private static final class Unusable extends RuntimeException {
    Unusable() {
      super(null, null, false, false);
    }
  }

  private static RunExecution execution(JsonNode n) {
    return new RunExecution(whole(n, "number"), time(n, "started"), absent(n, "ended") ? null : time(n, "ended"));
  }

  private static RunLayout layout(JsonNode n) {
    return new RunLayout(list(n, "nodes", RunDetailsClient::node), list(n, "hops", RunDetailsClient::hop),
        list(n, "notes", RunDetailsClient::note), bool(n, "truncated"));
  }

  private static RunLayoutNode node(JsonNode n) {
    return new RunLayoutNode(text(n, "name"), whole(n, "copy"), textOrNull(n, "type"), textOrNull(n, "category"),
        bool(n, "missing"), place(n, "x"), place(n, "y"), absent(n, "copies") ? null : whole(n, "copies"));
  }

  private static RunLayoutHop hop(JsonNode n) {
    return new RunLayoutHop(text(n, "from"), whole(n, "fromCopy"), text(n, "to"), whole(n, "toCopy"),
        one(n, "kind", HOPS), bool(n, "enabled"));
  }

  private static RunLayoutNote note(JsonNode n) {
    String text = textOrNull(n, "text");
    return new RunLayoutNote(text == null ? "" : text, place(n, "x"), place(n, "y"), place(n, "width"), place(n, "height"));
  }

  private static RunStep step(JsonNode n) {
    return new RunStep(text(n, "name"), one(n, "state", STATES), count(n, "read"), count(n, "written"), count(n, "input"),
        count(n, "output"), count(n, "updated"), count(n, "rejected"), count(n, "errors"), count(n, "ms"),
        absent(n, "rowsPerSecond") ? null : count(n, "rowsPerSecond"));
  }

  private static RunEntry entry(JsonNode n) {
    return new RunEntry(text(n, "name"), whole(n, "copy"), whole(n, "execution"), one(n, "state", STATES),
        time(n, "started"), absent(n, "ended") ? null : time(n, "ended"), absent(n, "ms") ? null : count(n, "ms"),
        absent(n, "result") ? null : bool(n, "result"), absent(n, "errors") ? null : count(n, "errors"),
        bool(n, "opens"));
  }

  private static boolean absent(JsonNode n, String field) {
    return n.path(field).isMissingNode() || n.path(field).isNull();
  }

  private static <T> List<T> list(JsonNode n, String field, Function<JsonNode, T> each) {
    JsonNode items = n.path(field);
    need(items.isArray() && items.size() <= MAX_LIST);
    List<T> out = new ArrayList<>();
    for (JsonNode item : items) {
      out.add(each.apply(item));
    }
    return out;
  }

  private static String textOrNull(JsonNode n, String field) {
    return absent(n, field) ? null : text(n, field);
  }

  private static String text(JsonNode n, String field) {
    need(n.path(field).isString());
    String s = n.path(field).asString();
    need(s.length() <= MAX_STRING);
    return s;
  }

  private static String one(JsonNode n, String field, Set<String> of) {
    String s = text(n, field);
    need(of.contains(s));
    return s;
  }

  private static boolean bool(JsonNode n, String field) {
    need(n.path(field).isBoolean());
    return n.path(field).asBoolean();
  }

  /** Where something is drawn; can be negative. */
  private static int place(JsonNode n, String field) {
    need(n.path(field).isIntegralNumber() && n.path(field).canConvertToInt());
    return n.path(field).asInt();
  }

  private static int whole(JsonNode n, String field) {
    int i = place(n, field);
    need(i >= 0);
    return i;
  }

  private static long count(JsonNode n, String field) {
    need(n.path(field).isIntegralNumber() && n.path(field).canConvertToLong() && n.path(field).asLong() >= 0);
    return n.path(field).asLong();
  }

  private static Instant time(JsonNode n, String field) {
    try {
      return Instant.parse(text(n, field));
    } catch (DateTimeException e) {
      throw new Unusable();
    }
  }

  private static void need(boolean ok) {
    if (!ok) {
      throw new Unusable();
    }
  }
}
