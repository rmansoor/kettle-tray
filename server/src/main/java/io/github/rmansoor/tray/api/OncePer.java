package io.github.rmansoor.tray.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Says whether something counts as new: the first time, and again once a while has passed. For an audit line of what a
 * page polls. The server alone decides, from who asks for what, so nothing a caller sends can keep a line out.
 */
final class OncePer {

  private final Duration time;
  private final Clock clock;
  /** Oldest first. Forgetting one early only means an extra line. */
  private final LinkedHashMap<Object, Instant> seen = new LinkedHashMap<>();
  private final int max;

  OncePer(Duration time, Clock clock, int max) {
    this.time = time;
    this.clock = clock;
    this.max = max;
  }

  synchronized boolean isNew(Object what) {
    Instant now = clock.instant();
    Instant last = seen.get(what);
    if (last != null && now.isBefore(last.plus(time)) && !now.isBefore(last)) {
      return false;
    }
    seen.remove(what);
    seen.put(what, now);
    if (seen.size() > max) {
      Map.Entry<Object, Instant> oldest = seen.entrySet().iterator().next();
      seen.remove(oldest.getKey());
    }
    return true;
  }
}
