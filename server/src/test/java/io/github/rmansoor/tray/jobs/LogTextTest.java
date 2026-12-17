package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class LogTextTest {

  @Test
  void whatFitsStaysAsItIs() {
    LogText t = new LogText(1000);
    t.add("one\ntwo\n");
    t.add("three");
    assertThat(t).hasToString("one\ntwo\nthree");
    assertThat(t.shortened()).isFalse();
  }

  @Test
  void aLongLogKeepsItsStartAndItsEndAndSaysHowMuchIsMissing() {
    LogText t = new LogText(50_000);
    StringBuilder all = new StringBuilder();
    for (int i = 0; i < 20_000; i++) {
      String line = "Zeile " + i + " äöü\n";
      all.append(line);
      t.add(line);
    }
    String kept = t.toString();
    assertThat(t.shortened()).isTrue();
    int note = kept.indexOf("[Tray: ");
    assertThat(all.toString()).startsWith(kept.substring(0, note)).endsWith(kept.substring(kept.indexOf('\n', note) + 1));
    assertThat(kept.substring(0, note).getBytes(StandardCharsets.UTF_8).length).isBetween(9_900, 10_000);
    int size = kept.getBytes(StandardCharsets.UTF_8).length;
    assertThat(size).isBetween(49_900, 50_100);
    int left = all.toString().getBytes(StandardCharsets.UTF_8).length - 50_000;
    assertThat(kept).contains("[Tray: the log was too long to keep whole; " + left / 1024 + " KB are left out here]\n");
  }

  @Test
  void aGapIsMarkedWhereItIs() {
    LogText t = new LogText(1000);
    t.add("start\n");
    t.skip();
    t.add("end\n");
    assertThat(t.toString()).startsWith("start\n[Tray: ").endsWith("left out here]\nend\n");
    assertThat(t.shortened()).isTrue();
  }
}
