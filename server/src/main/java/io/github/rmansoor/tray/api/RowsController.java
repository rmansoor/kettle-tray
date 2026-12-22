package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.RowsRequest;
import io.github.rmansoor.tray.jobs.RowsService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Rows from a transformation on a worker (CWDI-332), for whoever may submit jobs. Answer: JSON lines. */
@RestController
@RequestMapping("/api/v1/rows")
class RowsController {

  private final RowsService rows;

  RowsController(RowsService rows) {
    this.rows = rows;
  }

  @PostMapping
  void read(@Valid @RequestBody RowsRequest request, Authentication auth, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    rows.read(request, JobController.caller(auth), () -> {
      response.setStatus(HttpServletResponse.SC_OK);
      response.setContentType("application/x-ndjson");
      response.setCharacterEncoding("UTF-8");
      return response.getOutputStream();
    });
  }
}
