package io.github.rmansoor.tray.config;

import java.util.List;
import java.util.Map;

/** Test access to {@link StartupSafety}'s package-private check. */
public final class StartupSafetyProbe {

  public record Result(String modeLine, List<String> warnings, List<String> problems) {}

  private StartupSafetyProbe() {}

  public static Result check(TrayProperties p, Map<String, String> settings) {
    StartupSafety.Result r = StartupSafety.check(p, settings::get);
    return new Result(r.modeLine(), r.warnings(), r.problems());
  }

  public static String weakness(String token) {
    return StartupSafety.weakness(token);
  }
}
