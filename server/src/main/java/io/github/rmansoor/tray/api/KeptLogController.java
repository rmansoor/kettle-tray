package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.KeptLog;
import io.github.rmansoor.tray.api.Dtos.RunDetails;
import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.runs.KeptLogs;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
 * What Tray keeps of an ended run (CWDI-250): whether there is a log, the log, and the run's final figures with its
 * diagram. Admin only (SecurityConfig), never cached. Every reading is written to the audit log, and before anything is
 * sent: without an audit line, or with the audit log turned off, nobody gets a log.
 */
@RestController
class KeptLogController {

  private static final Logger AUDIT = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  private static final String RUN = "/api/v1/runs/{workerId}/{carteId}/kept";

  private final KeptLogs kept;
  private final BooleanSupplier auditOn;
  private final Consumer<String> audit;

  @Autowired
  KeptLogController(KeptLogs kept) {
    this(kept, AUDIT::isInfoEnabled, AUDIT::info);
  }

  KeptLogController(KeptLogs kept, BooleanSupplier auditOn, Consumer<String> audit) {
    this.kept = kept;
    this.auditOn = auditOn;
    this.audit = audit;
  }

  @GetMapping(RUN)
  ResponseEntity<KeptLog> status(@PathVariable String workerId, @PathVariable String carteId) {
    return answer(kept.status(workerId, carteId));
  }

  @GetMapping(RUN + "/log")
  ResponseEntity<RunLog> log(@PathVariable String workerId, @PathVariable String carteId,
      @RequestParam(defaultValue = "0") int from, Authentication caller) {
    if (from < 0) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "from must be at least 0");
    }
    audit("kept run log read", workerId, carteId, " from=" + from, caller);
    return answer(kept.read(workerId, carteId, from));
  }

  // All values as sent: Spring would split a single one at its commas.
  @GetMapping(RUN + "/details")
  ResponseEntity<RunDetails> details(@PathVariable String workerId, @PathVariable String carteId,
      @RequestParam MultiValueMap<String, String> query, Authentication caller) {
    var path = RunDetailsController.path(query.get("path"));
    audit("kept run details read", workerId, carteId, "", caller);
    return answer(kept.details(workerId, carteId, path));
  }

  private void audit(String what, String workerId, String carteId, String more, Authentication caller) {
    if (!auditOn.getAsBoolean()) {
      throw new ApiException(HttpStatus.CONFLICT, "audit_off", "Tray's audit log is turned off, so it shows no kept logs. "
          + "Set logging.level.io.github.rmansoor.tray.audit to INFO.");
    }
    // Both come from the caller here, before anything is looked up; keep them on one line.
    audit.accept(what + " worker=" + oneLine(workerId) + " run=" + oneLine(carteId) + more + " actor=" + caller.getName());
  }

  private static String oneLine(String s) {
    return s.replaceAll("\\p{Cntrl}", "?");
  }

  private static <T> ResponseEntity<T> answer(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
