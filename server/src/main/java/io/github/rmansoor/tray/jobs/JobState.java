package io.github.rmansoor.tray.jobs;

/**
 * A job's life: {@code QUEUED → DISPATCHED → RUNNING → FINISHED | FAILED}. A queued job can be {@code CANCELLED};
 * a running one whose worker disappears is {@code LOST}.
 */
public enum JobState {
  QUEUED, DISPATCHED, RUNNING, FINISHED, FAILED, CANCELLED, LOST;

  /** Still waiting or running: not yet in a final state. */
  public boolean isActive() {
    return this == QUEUED || this == DISPATCHED || this == RUNNING;
  }
}
