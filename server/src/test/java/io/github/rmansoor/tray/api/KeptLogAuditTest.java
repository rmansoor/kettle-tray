package io.github.rmansoor.tray.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.runs.KeptLogs;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.util.LinkedMultiValueMap;

/** The audit line comes first: when it can't be written, the log isn't even read from the database (CWDI-250). */
class KeptLogAuditTest {

  private final KeptLogs kept = mock(KeptLogs.class);
  private final TestingAuthenticationToken admin = new TestingAuthenticationToken("admin", null);

  @Test
  void aFailedAuditMeansNoLog() {
    KeptLogController c = new KeptLogController(kept, () -> true, line -> {
      throw new IllegalStateException("no space left");
    });
    assertThatThrownBy(() -> c.log("w1", "c1", 0, admin)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> c.details("w1", "c1", new LinkedMultiValueMap<>(), admin)).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(kept);
  }

  @Test
  void theLineIsThereBeforeTheLogIsRead() {
    List<String> order = new ArrayList<>();
    when(kept.read("w1", "c\n1", 5)).thenAnswer(i -> {
      order.add("read");
      return new RunLog("x\n", 7, false, false, false);
    });
    new KeptLogController(kept, () -> true, order::add).log("w1", "c\n1", 5, admin);
    assertThat(order).containsExactly("kept run log read worker=w1 run=c?1 from=5 actor=admin", "read");
  }
}
