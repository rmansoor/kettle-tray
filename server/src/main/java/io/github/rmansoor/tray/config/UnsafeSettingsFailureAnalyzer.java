package io.github.rmansoor.tray.config;

import io.github.rmansoor.tray.config.StartupSafety.UnsafeSettingsException;
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** CWDI-462: prints why Tray won't start in its mode as a plain list, without a stack trace. */
public class UnsafeSettingsFailureAnalyzer extends AbstractFailureAnalyzer<UnsafeSettingsException> {

  @Override
  protected FailureAnalysis analyze(Throwable root, UnsafeSettingsException cause) {
    StringBuilder d = new StringBuilder(cause.result().modeLine()).append(System.lineSeparator())
        .append("These settings aren't safe for it:");
    for (String p : cause.result().problems()) {
      d.append(System.lineSeparator()).append("  - ").append(p);
    }
    return new FailureAnalysis(d.toString(),
        "Fix each setting above and start Tray again. For a try-out on one machine, set TRAY_MODE=evaluation and "
            + "server.address=127.0.0.1 instead.", cause);
  }
}
