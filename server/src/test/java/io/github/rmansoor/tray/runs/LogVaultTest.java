package io.github.rmansoor.tray.runs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rmansoor.tray.runs.LogVault.CantOpen;
import io.github.rmansoor.tray.runs.LogVault.Problem;
import io.github.rmansoor.tray.runs.LogVault.Sealed;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.util.unit.DataSize;

@ExtendWith(OutputCaptureExtension.class)
class LogVaultTest {

  private static final byte[] TEXT = "password=hunter2 in a log line\n".repeat(50).getBytes(StandardCharsets.UTF_8);

  static String newKey() {
    byte[] b = new byte[32];
    new SecureRandom().nextBytes(b);
    return Base64.getEncoder().encodeToString(b);
  }

  private static RunLogProperties props(String key, String file, String... old) {
    return new RunLogProperties(key, file, List.of(old), 14, DataSize.ofMegabytes(5), DataSize.ofGigabytes(2));
  }

  private static LogVault vault(String key, String... old) {
    return new LogVault(props(key, "", old));
  }

  @Test
  void whatIsSealedCanBeOpenedAndShowsNothing() {
    LogVault v = vault(newKey());
    Sealed a = v.seal("log", "w1", "c1", TEXT);
    assertThat(v.open(a.keyId(), "log", "w1", "c1", a.data())).isEqualTo(TEXT);
    assertThat(a.data().length).as("compressed").isLessThan(TEXT.length / 4);
    assertThat(new String(a.data(), StandardCharsets.ISO_8859_1)).doesNotContain("hunter2");
    assertThat(v.seal("log", "w1", "c1", TEXT).data()).as("a new nonce each time").isNotEqualTo(a.data());
  }

  @Test
  void aRecordOnlyOpensInItsOwnPlaceUnchangedAndWithItsKey() {
    String key = newKey();
    LogVault v = vault(key);
    Sealed a = v.seal("log", "w1", "c1", TEXT);
    for (List<String> place : List.of(List.of("log", "w1", "c2"), List.of("log", "w2", "c1"), List.of("details", "w1", "c1"),
        List.of("log", "w1c", "1"))) {
      assertThatThrownBy(() -> v.open(a.keyId(), place.get(0), place.get(1), place.get(2), a.data())).isInstanceOf(CantOpen.class);
    }
    for (int i : new int[] {0, 1, 13, a.data().length - 1}) {
      byte[] changed = a.data().clone();
      changed[i] ^= 1;
      assertThatThrownBy(() -> v.open(a.keyId(), "log", "w1", "c1", changed)).isInstanceOf(CantOpen.class);
    }
    assertThatThrownBy(() -> v.open(a.keyId(), "log", "w1", "c1", new byte[5])).isInstanceOf(CantOpen.class);

    LogVault other = vault(newKey());
    assertThat(other.has(a.keyId())).isFalse();
    assertThatThrownBy(() -> other.open(a.keyId(), "log", "w1", "c1", a.data())).isInstanceOf(CantOpen.class);

    LogVault next = vault(newKey(), key);
    assertThat(next.open(a.keyId(), "log", "w1", "c1", a.data())).as("an older key still reads").isEqualTo(TEXT);
    assertThat(next.seal("log", "w1", "c1", TEXT).keyId()).as("but doesn't encrypt").isNotEqualTo(a.keyId());
  }

  @Test
  void aFileHoldsTheKeyAndOlderOnes(@TempDir Path dir) throws Exception {
    String now = newKey();
    String before = newKey();
    Sealed a = vault(before).seal("log", "w1", "c1", TEXT);
    Path file = Files.writeString(dir.resolve("keys"), now + "\n" + before + "\n");
    LogVault v = new LogVault(props("", file.toString()));
    assertThat(v.problem()).isNull();
    assertThat(v.open(a.keyId(), "log", "w1", "c1", a.data())).isEqualTo(TEXT);
    assertThat(v.seal("log", "w1", "c1", TEXT).keyId()).isEqualTo(vault(now).seal("log", "w1", "c1", TEXT).keyId());
  }

  @Test
  void withoutAUsableKeyNothingIsKeptAndNoKeyIsEverShown(CapturedOutput out, @TempDir Path dir) throws Exception {
    assertThat(vault("").problem()).isEqualTo(Problem.NO_KEY);

    String key = newKey();
    String tooShort = key.substring(0, 20);
    String notBase64 = key.substring(0, 30) + "!*" + key.substring(32);
    assertThat(vault(tooShort).problem()).isEqualTo(Problem.BAD_KEY);
    assertThat(vault(notBase64).problem()).isEqualTo(Problem.BAD_KEY);
    assertThat(new LogVault(props("", key)).problem()).as("the key where the file's name belongs").isEqualTo(Problem.BAD_KEY);
    assertThat(new LogVault(props("", dir.resolve("none").toString())).problem()).isEqualTo(Problem.BAD_KEY);
    assertThat(new LogVault(props("", Files.createFile(dir.resolve("empty")).toString())).problem()).isEqualTo(Problem.BAD_KEY);

    LogVault good = vault(key, notBase64);
    assertThat(good.problem()).as("an unusable older key doesn't matter for new logs").isNull();
    assertThatThrownBy(() -> good.open("00000000", "log", "w", "c", new byte[40])).hasMessageNotContaining(key.substring(0, 8));

    for (String text : List.of(out.toString(), props(key, key, key).toString())) {
      for (int i = 0; i + 6 <= key.length(); i++) {
        assertThat(text).doesNotContain(key.substring(i, i + 6));
      }
    }
  }
}
