package io.github.rmansoor.tray.registry;

import org.springframework.http.HttpStatus;

/** A request Tray refuses, carried to the client as {@code {"error": code, "message": ...}}. */
public class ApiException extends RuntimeException {

  private final HttpStatus status;
  private final String code;
  private final Integer retryAfterSeconds;

  public ApiException(HttpStatus status, String code, String message) {
    this(status, code, message, null);
  }

  /** @param retryAfterSeconds when the same request may work, for the Retry-After header; null when it won't */
  public ApiException(HttpStatus status, String code, String message, Integer retryAfterSeconds) {
    super(message);
    this.status = status;
    this.code = code;
    this.retryAfterSeconds = retryAfterSeconds;
  }

  /** 409 for something that works again by itself in a moment, unlike {@link #invalidState}. */
  public static ApiException tryAgain(String message, int retryAfterSeconds) {
    return new ApiException(HttpStatus.CONFLICT, "try_again", message, retryAfterSeconds);
  }

  /** For the Retry-After header; null when there is none. */
  public Integer retryAfterSeconds() {
    return retryAfterSeconds;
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

  /** 403 for a missing or wrong worker secret. */
  public static ApiException workerSecret(String workerId, boolean missing) {
    return new ApiException(HttpStatus.FORBIDDEN, missing ? "worker_secret_required" : "worker_secret_mismatch",
        "Worker " + workerId + " is registered with a different secret"
            + (missing ? ", and none was sent" : "")
            + ". An admin can reset it (POST /api/v1/workers/" + workerId + "/reset-secret).");
  }

  public static ApiException invalidState(String message) {
    return new ApiException(HttpStatus.CONFLICT, "invalid_state", message);
  }
}
