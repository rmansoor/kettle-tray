package io.github.rmansoor.tray.runs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.rmansoor.tray.MutableClock;
import io.github.rmansoor.tray.events.RunEvent;
import io.github.rmansoor.tray.runs.StreamedLogs.Streamed;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The logs of running runs as workers stream them (CWDI-651). */
class StreamedLogsTest {

  private final LogVault vault = mock(LogVault.class);
  private final MutableClock clock = new MutableClock(Instant.parse("2027-01-01T10:00:00Z"));
  private StreamedLogs logs;

  @BeforeEach
  void setUp() {
    logs = new StreamedLogs(vault, clock);
  }

  private static RunEvent line(int nr, int prev, String text) {
    Map<String, Object> d = new LinkedHashMap<>();
    d.put("nr", nr);
    d.put("prev", prev);
    d.put("text", text);
    return new RunEvent(0, "job", 0, "logline", Map.of("type", "run"), d);
  }

  private static RunEvent end(Integer lastLine, Integer gapFrom) {
    Map<String, Object> d = new LinkedHashMap<>();
    d.put("state", "finished");
    if (lastLine != null) {
      d.put("lastLine", lastLine);
    }
    if (gapFrom != null) {
      d.put("gapFrom", gapFrom);
    }
    return new RunEvent(0, "job", 0, "end", Map.of("type", "run"), d);
  }

  private void push(RunEvent... events) {
    logs.accept("w1", "c1", List.of(events));
  }

  @Test
  void aWholeStreamIsTheWholeLog() {
    push(line(10, 0, "a"), line(12, 10, "b"));
    push(line(17, 12, "c"), end(17, null));
    Streamed s = logs.peek("w1", "c1").orElseThrow();
    assertThat(s.complete()).isTrue();
    assertThat(s.text()).isEqualTo("a\nb\nc\n");
    assertThat(s.lastNr()).isEqualTo(17);
  }

  @Test
  void notWholeBeforeItsEnd() {
    push(line(10, 0, "a"));
    Streamed s = logs.peek("w1", "c1").orElseThrow();
    assertThat(s.complete()).isFalse();
    assertThat(s.lastNr()).isEqualTo(10);
  }

  @Test
  void aStreamIsEndingUntilItsEndOrABreak() {
    assertThat(logs.ending("w1", "c1")).as("no stream").isFalse();
    push(line(10, 0, "a"));
    assertThat(logs.ending("w1", "c1")).isTrue();
    push(line(14, 12, "c"));
    assertThat(logs.ending("w1", "c1")).as("broken: nothing to wait for").isFalse();
    logs.forget("w1", "c1");
    push(line(10, 0, "a"), end(10, null));
    assertThat(logs.ending("w1", "c1")).isFalse();
  }

  @Test
  void aLostPushStopsTheStreamAtItsLastLine() {
    push(line(10, 0, "a"), line(12, 10, "b"));
    // the push with line 15 was lost
    push(line(20, 15, "d"), line(22, 20, "e"), end(22, null));
    Streamed s = logs.peek("w1", "c1").orElseThrow();
    assertThat(s.complete()).isFalse();
    assertThat(s.text()).isEqualTo("a\nb\n");
    assertThat(s.lastNr()).isEqualTo(12); // the rest is fetched from line 13 on
  }

  @Test
  void aTailTheWorkerDidntStreamIsFetched() {
    push(line(10, 0, "a"), end(30, null));
    Streamed s = logs.peek("w1", "c1").orElseThrow();
    assertThat(s.complete()).isFalse();
    assertThat(s.lastNr()).isEqualTo(10);
  }

  @Test
  void linesFromTheWorkersGapOnAreLeftOut() {
    push(line(10, 0, "a"), line(12, 10, "b"), line(14, 12, "c"), end(40, 13));
    Streamed s = logs.peek("w1", "c1").orElseThrow();
    assertThat(s.complete()).isFalse();
    assertThat(s.text()).isEqualTo("a\nb\n");
    assertThat(s.lastNr()).isEqualTo(12);
  }

  @Test
  void aStreamThatMissedTheStartIsNotUsed() {
    // Tray restarted while the run ran: the first line it sees follows one it never had
    push(line(50, 40, "x"), line(51, 50, "y"), end(51, null));
    assertThat(logs.peek("w1", "c1")).isEmpty();
  }

  @Test
  void aRunOverTheCapIsFetchedWhole() {
    String big = "x".repeat(10_000);
    List<RunEvent> events = new ArrayList<>();
    int prev = 0;
    for (int nr = 1; nr <= 600; nr++) { // about 6 MB
      events.add(line(nr, prev, big));
      prev = nr;
    }
    events.add(end(prev, null));
    logs.accept("w1", "c1", events);
    assertThat(logs.peek("w1", "c1")).isEmpty();
    assertThat(logs.heldBytes()).isZero();
  }

  @Test
  void aLineOver16KiBIsCut() {
    String big = "é".repeat(20_000); // 40,000 bytes
    push(line(1, 0, big), end(1, null));
    Streamed s = logs.peek("w1", "c1").orElseThrow();
    String kept = s.text().substring(0, s.text().length() - 1);
    assertThat(kept).endsWith(StreamedLogs.CUT);
    assertThat(kept.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(StreamedLogs.MAX_LINE);
    assertThat(kept).doesNotContain("\uFFFD");
  }

  @Test
  void nothingIsHeldWhenTrayKeepsNoLogs() {
    when(vault.problem()).thenReturn(LogVault.Problem.NO_KEY);
    push(line(1, 0, "a"), end(1, null));
    assertThat(logs.peek("w1", "c1")).isEmpty();
    assertThat(logs.size()).isZero();
  }

  @Test
  void theEndOfARunThatStreamsNoLinesHoldsNothing() {
    push(end(null, null));
    assertThat(logs.size()).isZero();
  }

  @Test
  void forgottenAndStaleStreamsFreeTheirMemory() {
    push(line(1, 0, "abc"));
    assertThat(logs.heldBytes()).isEqualTo(4);
    logs.forget("w1", "c1");
    assertThat(logs.heldBytes()).isZero();
    push(line(1, 0, "abc"));
    clock.advance(StreamedLogs.TTL.plus(Duration.ofMinutes(1)));
    logs.dropStale();
    assertThat(logs.size()).isZero();
    assertThat(logs.heldBytes()).isZero();
  }
}
