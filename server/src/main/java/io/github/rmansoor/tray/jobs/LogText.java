package io.github.rmansoor.tray.jobs;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;

/** Puts a log together within a limit (CWDI-250): its first fifth and its end, by whole lines, and how much is left out. */
final class LogText {

  private final int headMax;
  private final int tailMax;
  private final StringBuilder head = new StringBuilder();
  private final Deque<String> tail = new ArrayDeque<>();
  private int headBytes;
  private int tailBytes;
  private boolean headFull;
  private long leftOut;
  private boolean gap;

  LogText(int maxBytes) {
    this.headMax = maxBytes / 5;
    this.tailMax = maxBytes - headMax;
  }

  void add(String text) {
    for (int at = 0; at < text.length(); ) {
      int nl = text.indexOf('\n', at);
      int end = nl < 0 ? text.length() : nl + 1;
      addLine(text.substring(at, end));
      at = end;
    }
  }

  private void addLine(String line) {
    int bytes = bytes(line);
    if (!headFull && headBytes + bytes <= headMax) {
      head.append(line);
      headBytes += bytes;
      return;
    }
    headFull = true;
    tail.addLast(line);
    tailBytes += bytes;
    while (tailBytes > tailMax) {
      int out = bytes(tail.removeFirst());
      tailBytes -= out;
      leftOut += out;
    }
  }

  /** What comes next doesn't follow on from what is here. */
  void skip() {
    headFull = true;
    gap = true;
    addLine("[Tray: the log was too long to fetch; a part is left out here]\n");
  }

  boolean shortened() {
    return gap || leftOut > 0;
  }

  @Override
  public String toString() {
    StringBuilder all = new StringBuilder(head);
    if (leftOut > 0) {
      all.append("[Tray: the log was too long to keep whole; ").append(Math.max(1, leftOut / 1024)).append(" KB are left out here]\n");
    }
    tail.forEach(all::append);
    return all.toString();
  }

  private static int bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }
}
