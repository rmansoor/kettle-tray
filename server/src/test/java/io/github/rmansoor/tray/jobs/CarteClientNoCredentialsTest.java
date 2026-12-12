package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.registry.WorkerRepository;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** CWDI-217: a worker on an older plugin, and no shared Carte account configured: Tray can't sign in, so says so. */
class CarteClientNoCredentialsTest {

  @Test
  void refusesWithoutCallingTheWorker() throws Exception {
    WorkerDialer dialer = mock(WorkerDialer.class);
    WorkerRepository workers = mock(WorkerRepository.class);
    when(workers.find("old")).thenReturn(Optional.empty());
    TrayProperties props = mock(TrayProperties.class);
    when(props.carte()).thenReturn(new TrayProperties.Carte("", ""));
    CarteClient client = new CarteClient(dialer, props, JsonMapper.builder().build(), workers, Clock.systemUTC());

    CarteClient.Outcome outcome = client.start("old", "http://127.0.0.1:1", "6f1c2d7e-0001-4a1b-8c2d-000000000001",
        "job", "file", "/etl/a.kjb", null, Map.of(), Map.of());
    assertThat(outcome).isInstanceOf(CarteClient.Refused.class);
    assertThat(((CarteClient.Refused) outcome).message())
        .isEqualTo("Tray has no way to sign in to this worker: its Tray plugin is older than CWDI-217 and "
            + "tray.carte.username is empty");
    assertThat(client.stop("old", "http://127.0.0.1:1", "job", "n", "c")).endsWith("couldn't ask Carte to stop the run");
    verify(dialer, never()).execute(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.any());
  }
}
