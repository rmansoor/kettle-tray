package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.config.TrayProperties;
import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Which addresses Tray may connect to for a worker. The same rules apply when a worker registers
 * ({@link AdvertisedUrlPolicy}) and every time Tray connects to it ({@code WorkerDialer}):
 * <ul>
 *   <li>never a loopback, link-local (cloud metadata), wildcard or multicast address, unless Tray runs in dev mode;</li>
 *   <li>except a loopback address inside a loopback-only range of {@code tray.workers.allowed-cidrs} (for example
 *   127.0.0.1/32; a wide range such as 0.0.0.0/0 does not count):
 *   the Tray and worker that come with the Pentaho Server both listen on 127.0.0.1 only (CWDI-330);</li>
 *   <li>when {@code tray.workers.allowed-cidrs} is set, only addresses inside one of those ranges (dev mode too).</li>
 * </ul>
 */
@Component
public class WorkerAddressRules {

  private final boolean devMode;
  private final List<AddressRange> allowed;

  @Autowired
  public WorkerAddressRules(TrayProperties props) {
    this(props.devMode(), props.workers().allowedRanges());
  }

  public WorkerAddressRules(boolean devMode, List<AddressRange> allowed) {
    this.devMode = devMode;
    this.allowed = List.copyOf(allowed);
  }

  /** Why the address may not be used, or empty when it may. */
  public Optional<String> refusal(InetAddress a) {
    boolean namedLoopback = a.isLoopbackAddress() && allowed.stream().anyMatch(r -> r.isLoopbackOnly() && r.contains(a));
    if (!devMode && !namedLoopback
        && (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress())) {
      return Optional.of("must not point to a loopback, link-local, wildcard or multicast address");
    }
    if (!allowed.isEmpty() && allowed.stream().noneMatch(r -> r.contains(a))) {
      return Optional.of("is outside the allowed worker address ranges (tray.workers.allowed-cidrs)");
    }
    return Optional.empty();
  }

  public boolean devMode() {
    return devMode;
  }
}
