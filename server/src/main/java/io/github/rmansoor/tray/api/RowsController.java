package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.RowsRequest;
import io.github.rmansoor.tray.jobs.RowsService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.security.TrayRoles;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Rows from a transformation on a worker (CWDI-332), for whoever may submit jobs; and the rows of a preview job
 * (CWDI-329), for its submitter and admins. Answer: JSON lines.
 */
@RestController
class RowsController {

  /** The media type of an Arrow IPC stream. */
  static final String ARROW_STREAM = "application/vnd.apache.arrow.stream";

  private final RowsService rows;
  private final PrivateLink link;

  RowsController(RowsService rows, PrivateLink link) {
    this.rows = rows;
    this.link = link;
  }

  @GetMapping("/api/v1/jobs/{jobId}/rows")
  void preview(@PathVariable String jobId, Authentication auth, HttpServletRequest request,
      HttpServletResponse response) {
    boolean admin = TrayRoles.isAdmin(auth);
    if (!admin && !link.of(request)) { // the rows are what people's data says; before anything is looked up
      throw new ApiException(HttpStatus.CONFLICT, "link_not_secure", "Tray sends a preview's rows only over https.");
    }
    response.setHeader("Cache-Control", "no-store");
    rows.readPreview(jobId, auth.getName(), admin, () -> {
      response.setStatus(HttpServletResponse.SC_OK);
      response.setContentType("application/x-ndjson");
      response.setCharacterEncoding("UTF-8");
      return response.getOutputStream();
    });
  }

  @PostMapping("/api/v1/rows")
  void read(@Valid @RequestBody RowsRequest request, Authentication auth, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    rows.read(request, JobController.caller(auth), () -> {
      response.setStatus(HttpServletResponse.SC_OK);
      if (request.arrow()) { // a data service scan (CWDI-492): an Arrow IPC stream, then Tray's end line
        response.setContentType(ARROW_STREAM);
      } else {
        response.setContentType("application/x-ndjson");
        response.setCharacterEncoding("UTF-8");
      }
      return response.getOutputStream();
    });
  }
}
