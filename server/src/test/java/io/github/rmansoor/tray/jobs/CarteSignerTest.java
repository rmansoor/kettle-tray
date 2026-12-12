package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class CarteSignerTest {

  /**
   * The same vector is in pentaho-kettle's TrayStopServletTest (the worker side), and was computed independently in
   * Python: Tray and the plugin must agree byte for byte.
   */
  @Test
  void matchesTheSharedTestVector() {
    String hash = new WorkerSecrets().hash("worker-secret-0123456789");
    String header = CarteSigner.sign(CarteSigner.key(hash), "POST", "/kettle/trayStop/",
        "{\"kind\":\"job\",\"carteId\":\"carte-1\"}".getBytes(StandardCharsets.UTF_8), 1_765_500_000L,
        "nonce-000000000001");
    assertThat(header).isEqualTo("v1 t=1765500000,n=nonce-000000000001,s=1CqZYBNi3nB5l4Fu8jmVdzmStivhTJDmOZkI_59Dj6o");
  }

  @Test
  void everySignatureHasAFreshNonce() {
    String hash = new WorkerSecrets().hash("worker-secret-0123456789");
    String a = CarteSigner.sign(hash, "POST", "/kettle/trayRun/", new byte[0], 1_765_500_000L);
    String b = CarteSigner.sign(hash, "POST", "/kettle/trayRun/", new byte[0], 1_765_500_000L);
    assertThat(a).isNotEqualTo(b).matches("v1 t=1765500000,n=[A-Za-z0-9_-]{24},s=[A-Za-z0-9_-]{43}");
  }
}
