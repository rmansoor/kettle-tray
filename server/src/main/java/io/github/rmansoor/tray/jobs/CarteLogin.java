package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.apache.hc.core5.http.HttpRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * When Tray may send the shared {@code tray.carte.*} login to a plugin worker (CWDI-236). Registering a worker takes
 * only the registration token, which every Carte holds, so a leaked token would otherwise be enough to register a host
 * and be sent the account:
 * <ul>
 *   <li>never to a worker that checks Tray's signature (CWDI-217);</li>
 *   <li>to any other only when {@code tray.workers.allowed-cidrs} says where workers live (the dialer enforces it);</li>
 *   <li>and only over https, unless {@code tray.carte.allow-http} is true.</li>
 * </ul>
 */
@Component
public class CarteLogin {

  private static final Logger log = LoggerFactory.getLogger(CarteLogin.class);
  private static final String NO_WAY = "Tray has no way to sign in to this worker: its Tray plugin is older than CWDI-217 and ";

  private final TrayProperties.Carte account;
  private final boolean rangesSet;

  public CarteLogin(TrayProperties props) {
    this.account = props.carte();
    this.rangesSet = !props.workers().allowedCidrs().isEmpty();
    if (account.username().isBlank()) {
      return;
    }
    if (!rangesSet) {
      log.warn("tray.carte.username is set but tray.workers.allowed-cidrs is empty: Tray doesn't send the login to any "
          + "worker, so workers whose Tray plugin is older than CWDI-217 get no jobs");
    } else if (account.allowHttp()) {
      log.warn("tray.carte.allow-http is on: the tray.carte login goes unencrypted to workers with an http:// address "
          + "whose Tray plugin is older than CWDI-217, and anyone on that network path can read it");
    }
  }

  /** True when the worker checks Tray's signature, so the login is never for it. */
  static boolean signs(WorkerRow w) {
    return w.can(RegistryService.SIGNED_DISPATCH);
  }

  /** Why Tray can't sign in to this worker to run jobs on it, or null when it can. */
  public String problem(WorkerRow w) {
    return problem(w, w.advertisedUrl());
  }

  /** The same for the address about to be dialled, which may not be the worker's newest one. */
  String problem(WorkerRow w, String dialled) {
    return signs(w) ? null : refusal(dialled);
  }

  private String refusal(String advertisedUrl) {
    if (account.username().isBlank()) {
      return NO_WAY + "tray.carte.username is empty";
    }
    if (!rangesSet) {
      return NO_WAY + "tray.workers.allowed-cidrs is empty, so Tray doesn't send it the shared Carte login";
    }
    if (!account.allowHttp() && !https(advertisedUrl)) {
      return NO_WAY + "its address isn't https, so Tray doesn't send it the shared Carte login unless "
          + "tray.carte.allow-http=true";
    }
    return null;
  }

  /** Adds the login to a call to this worker; refuses where {@link #problem} gives a reason, or for a signing worker. */
  void addTo(HttpRequest request, WorkerRow w, String dialled) {
    String problem = signs(w) ? "this worker checks Tray's signature and never gets the Carte login" : refusal(dialled);
    if (problem != null) {
      throw new IllegalStateException(problem);
    }
    request.setHeader("Authorization", "Basic " + Base64.getEncoder()
        .encodeToString((account.username() + ":" + account.password()).getBytes(StandardCharsets.UTF_8)));
  }

  private static boolean https(String url) {
    try {
      return "https".equalsIgnoreCase(URI.create(url).getScheme());
    } catch (RuntimeException e) {
      return false;
    }
  }
}
