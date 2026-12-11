package io.github.rmansoor.tray.runs;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RunStateTest {

  @ParameterizedTest
  @CsvSource(nullValues = "NULL", value = {
      "Waiting, NULL, WAITING",
      "Preparing executing, NULL, WAITING",
      "Initializing, NULL, WAITING",
      "Running, NULL, RUNNING",
      "Halting, NULL, RUNNING",
      "Paused, NULL, PAUSED",
      "Stopped, NULL, STOPPED",
      "Stopped (with errors), NULL, FAILED",
      "Finished, NULL, FINISHED",
      "Finished, 'step failed', FAILED",
      "Finished (with errors), NULL, FAILED",
      "'  finished  ', NULL, FINISHED",
      "Something new, NULL, WAITING",
      "NULL, NULL, WAITING",
  })
  void carteStatusWordsMapToRunStates(String status, String error, RunState expected) {
    assertThat(RunState.fromCarte(status, error)).isEqualTo(expected);
  }
}
