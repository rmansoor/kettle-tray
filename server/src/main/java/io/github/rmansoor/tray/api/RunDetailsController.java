package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.RunDetails;
import io.github.rmansoor.tray.api.Dtos.RunPart;
import io.github.rmansoor.tray.jobs.RunDetailsClient;
import io.github.rmansoor.tray.registry.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A run's steps or entries with their figures, and its layout, fetched from its worker on request (CWDI-247). Admin
 * only, as the run history and the log are (SecurityConfig). Never cached or stored.
 *
 * <p>The page asks every few seconds, so the audit has one line per caller and run, and another after ten minutes.
 */
@RestController
class RunDetailsController {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  private static final Pattern PART = Pattern.compile("(\\d{1,6}):(.{1,200})", Pattern.DOTALL);
  private static final Pattern LAYOUT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
  static final int MAX_PATH = 20;

  private record Opened(String caller, String workerId, String carteId) {}

  private final RunDetailsClient client;
  private final OncePer opened;

  RunDetailsController(RunDetailsClient client, Clock clock) {
    this.client = client;
    this.opened = new OncePer(Duration.ofMinutes(10), clock, 10_000);
  }

  // All values as sent: Spring would split a single one at its commas.
  @GetMapping("/api/v1/runs/{workerId}/{carteId}/details")
  ResponseEntity<RunDetails> details(@PathVariable String workerId, @PathVariable String carteId,
      @RequestParam MultiValueMap<String, String> query, Authentication caller) {
    String layoutId = query.getFirst("layoutId");
    if (layoutId != null && !LAYOUT_ID.matcher(layoutId).matches()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "layoutId isn't one that Tray returned");
    }
    RunDetails details = client.read(workerId, carteId, path(query.get("path")), layoutId);
    if (opened.isNew(new Opened(caller.getName(), workerId, carteId))) {
      audit.info("run details read worker={} run={} actor={}", workerId, carteId.replaceAll("\\p{Cntrl}", "?"),
          caller.getName()); // a worker chose the id; keep it on one line
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(details);
  }

  private static List<RunPart> path(List<String> values) {
    if (values == null) {
      return List.of();
    }
    List<RunPart> path = new ArrayList<>();
    for (String value : values) {
      Matcher m = PART.matcher(value);
      if (values.size() > MAX_PATH || !m.matches()) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
            "path must be copy:name, such as 0:Load, at most " + MAX_PATH + " times");
      }
      path.add(new RunPart(m.group(2), Integer.parseInt(m.group(1))));
    }
    return path;
  }
}
