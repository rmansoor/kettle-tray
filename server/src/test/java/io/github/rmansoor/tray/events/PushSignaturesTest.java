package io.github.rmansoor.tray.events;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.MutableClock;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PushSignaturesTest {

  /**
   * The worker side signs this push with TraySignature (pentaho-kettle's RunEventPusherTest has the same vector); it was
   * computed independently in Python, which also reproduces CWDI-217's vector. Both sides must agree byte for byte.
   */
  static final String PATH = "/api/v1/runs/6f1c2d7e-0001-4a1b-8c2d-000000000209/events";
  static final byte[] BODY = ("{\"workerId\":\"w1\",\"carteId\":\"carte-1\",\"events\":[{\"kind\":\"status\","
      + "\"at\":1765500000000,\"data\":{\"state\":\"running\"}}]}").getBytes(StandardCharsets.UTF_8);
  static final String VECTOR = "v1 t=1765500000,n=nonce-000000000002,s=bLHE1VFTai4R2sRjykQ9bYm_sgWh_CWVTFpDdN5RPXA";

  final String hash = new WorkerSecrets().hash("worker-secret-0123456789");
  MutableClock clock;
  PushSignatures signatures;

  @BeforeEach
  void setUp() {
    clock = new MutableClock(Instant.ofEpochSecond(1_765_500_000L));
    signatures = new PushSignatures(clock);
  }

  @Test
  void theSharedTestVectorIsAccepted() {
    assertThat(signatures.verify(VECTOR, hash, "POST", PATH, BODY)).isNull();
  }

  @Test
  void aChangedBodyPathMethodOrSecretDoesntMatch() {
    byte[] other = new String(BODY, StandardCharsets.UTF_8).replace("running", "finished").getBytes(StandardCharsets.UTF_8);
    assertThat(signatures.verify(VECTOR, hash, "POST", PATH, other)).isEqualTo("the signature doesn't match");
    assertThat(signatures.verify(VECTOR, hash, "POST", PATH.replace("0209", "0210"), BODY)).isEqualTo("the signature doesn't match");
    assertThat(signatures.verify(VECTOR, hash, "PUT", PATH, BODY)).isEqualTo("the signature doesn't match");
    String otherHash = new WorkerSecrets().hash("another-worker-secret-0123");
    assertThat(signatures.verify(VECTOR, otherHash, "POST", PATH, BODY)).isEqualTo("the signature doesn't match");
  }

  @Test
  void aSignatureIsAcceptedOnce() {
    assertThat(signatures.verify(VECTOR, hash, "POST", PATH, BODY)).isNull();
    assertThat(signatures.verify(VECTOR, hash, "POST", PATH, BODY)).isEqualTo("this signed push was already used");
  }

  @Test
  void aSignatureOutsideTheWindowIsRefused() {
    clock.advance(Duration.ofSeconds(PushSignatures.WINDOW_SECONDS + 1));
    assertThat(signatures.verify(VECTOR, hash, "POST", PATH, BODY)).contains("outside the 60 s window");
  }

  @Test
  void aMissingOrMalformedHeaderOrAMissingSecretIsRefused() {
    assertThat(signatures.verify(null, hash, "POST", PATH, BODY)).contains("must carry");
    assertThat(signatures.verify("v1 t=1,n=short,s=x", hash, "POST", PATH, BODY)).contains("malformed");
    assertThat(signatures.verify(VECTOR, null, "POST", PATH, BODY))
        .isEqualTo("Tray can't check this worker's pushes until its next report");
  }
}
