package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * CWBA-1502: the texts an API client or the Tray page shows name no product ("the server", not "the Pentaho Server"),
 * so a customer's brand never meets a hard-coded one. Log and audit lines are for operators and may name the product.
 */
class NeutralTextsTest {

  private static final Pattern LITERAL = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");
  private static final Pattern PRODUCT = Pattern.compile("pentaho|helix", Pattern.CASE_INSENSITIVE);

  @Test
  void stringLiteralsInMainSourcesNameNoProductExceptInLogLines() throws IOException {
    List<String> found = new ArrayList<>();
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        List<String> lines = Files.readAllLines(f);
        for (int i = 0; i < lines.size(); i++) {
          String line = lines.get(i).strip();
          if (line.startsWith("*") || line.startsWith("/*") || line.startsWith("//")) continue;
          int slashes = line.indexOf(" //");
          if (slashes >= 0 && line.indexOf('"') > slashes) continue;
          // Technical identifiers, never shown as a sentence: a key-hash label, the plugin manifest name, a URL path.
          if (line.contains("helix-worker-keys:") || line.contains("helix-plugin.json") || line.contains("host:port/pentaho")) {
            continue;
          }
          if (line.matches(".*\\b(audit|log|LOG|logger)\\.(info|warn|error|debug)\\(.*")) continue;
          Matcher m = LITERAL.matcher(line);
          while (m.find()) {
            if (PRODUCT.matcher(m.group(1)).find()) found.add(f.getFileName() + ":" + (i + 1) + ": " + line);
          }
        }
      }
    }
    assertThat(found).as("texts that name a product").isEmpty();
  }

  @Test
  void fixturesNameNoProduct() throws IOException {
    List<String> found = new ArrayList<>();
    try (Stream<Path> files = Files.walk(Path.of("../api/fixtures"))) {
      for (Path f : files.filter(p -> p.toString().endsWith(".json")).toList()) {
        if (PRODUCT.matcher(Files.readString(f)).find()) found.add(f.getFileName().toString());
      }
    }
    assertThat(found).as("fixtures that name a product").isEmpty();
  }
}
