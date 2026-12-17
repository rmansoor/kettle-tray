package io.github.rmansoor.tray.runs;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/** A run's state, normalised from Carte's status words (contract: RunState). */
public enum RunState {
  WAITING, RUNNING, PAUSED, STOPPED, FINISHED, FAILED,
  /** Its worker restarted, or was gone too long, before it reported the end: how it ended is not known (CWDI-340). Only Tray says so. */
  LOST;

  @JsonValue
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static RunState fromWire(String s) {
    return valueOf(s.toUpperCase(Locale.ROOT));
  }

  /** Ended: it won't change again. */
  public boolean isFinal() {
    return this == STOPPED || this == FINISHED || this == FAILED || this == LOST;
  }

  /**
   * Kettle's Trans/Job status words: Waiting, Preparing executing, Initializing, Running, Paused, Halting, Stopped,
   * Finished, and "(with errors)" variants. Anything with errors that has ended is a failure; an unknown word is
   * treated as still waiting rather than guessed as an outcome.
   */
  public static RunState fromCarte(String status, String error) {
    String s = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
    boolean errors = s.contains("with errors");
    if (s.startsWith("finished")) {
      return errors || (error != null && !error.isBlank()) ? FAILED : FINISHED;
    }
    if (s.startsWith("stopped")) {
      return errors ? FAILED : STOPPED;
    }
    if (s.startsWith("running") || s.startsWith("halting")) {
      return RUNNING;
    }
    if (s.startsWith("paused")) {
      return PAUSED;
    }
    return WAITING;
  }
}
