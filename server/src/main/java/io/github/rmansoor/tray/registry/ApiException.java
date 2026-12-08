package io.github.rmansoor.tray.registry;

import org.springframework.http.HttpStatus;

/** A request Tray refuses, carried to the client as {@code {"error": code, "message": ...}}. */
public class ApiException extends RuntimeException {

  private final HttpStatus status;
  private final String code;

  public ApiException(HttpStatus status, String code, String message) {
    super(message);
    this.status = status;
    this.code = code;
  }

  public HttpStatus status() {
    return status;
  }

  public String code() {
    return code;
  }

  public static ApiException unknownWorker(String workerId) {
    return new ApiException(HttpStatus.NOT_FOUND, "unknown_worker", "No worker " + workerId + "; register again.");
  }

  public static ApiException invalidState(String message) {
    return new ApiException(HttpStatus.CONFLICT, "invalid_state", message);
  }
}
