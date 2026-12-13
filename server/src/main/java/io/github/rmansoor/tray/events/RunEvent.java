package io.github.rmansoor.tray.events;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

/**
 * One event from a worker about a live run (CWDI-209). Matches the shape Studio Pipelines' {@code RunEvent} expects:
 * {@code seq, runId, at, kind, source, data}. Workers push batches of these; Tray buffers and serves them.
 *
 * <p>Kind values: {@code status}, {@code metrics}, {@code log}, {@code error}, {@code end}.
 * Workers never send {@code rows}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RunEvent(
    long seq,
    String runId,
    long at,
    String kind,
    Map<String, Object> source,
    Map<String, Object> data) {

  static final int MAX_DATA_ENTRIES = 50;

  static final java.util.Set<String> VALID_KINDS =
      java.util.Set.of("status", "metrics", "log", "error", "end");
}
