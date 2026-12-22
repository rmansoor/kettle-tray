package io.github.rmansoor.tray.registry;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Checks the address a worker asks Tray to dial back. Tray calls that address with the cluster
 * service account, so a token holder must not be able to point it at Tray's own host or at a
 * link-local metadata service (SSRF). Outside dev mode Tray rejects non-http(s) URLs and any host
 * that is, or resolves to, a loopback, link-local, wildcard or multicast address, and with
 * {@code tray.workers.allowed-cidrs} set, any address outside those ranges ({@link WorkerAddressRules}).
 * A name that doesn't resolve yet is accepted, since DNS for a new pod can lag its first
 * registration; {@code WorkerDialer} checks the address again every time Tray connects.
 * A loopback address on Tray's own port is always refused, dev mode too: a worker must not
 * register Tray itself (CWDI-330, where loopback workers can be allowed).
 */
@Component
public class AdvertisedUrlPolicy {

  private static final Logger log = LoggerFactory.getLogger(AdvertisedUrlPolicy.class);

  private final WorkerAddressRules rules;
  private final Resolver resolver;
  /** The port Tray listens on, or 0 while it isn't known. */
  private final IntSupplier trayPort;

  /** Name lookup, replaceable in tests. */
  @FunctionalInterface
  public interface Resolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  @Autowired
  public AdvertisedUrlPolicy(WorkerAddressRules rules, Environment env) {
    // local.server.port is the port actually bound (also when server.port=0); server.port before that
    this(rules, InetAddress::getAllByName, () -> env.getProperty("local.server.port", Integer.class,
        env.getProperty("server.port", Integer.class, 8080)));
  }

  AdvertisedUrlPolicy(WorkerAddressRules rules, Resolver resolver) {
    this(rules, resolver, () -> 0);
  }

  AdvertisedUrlPolicy(WorkerAddressRules rules, Resolver resolver, IntSupplier trayPort) {
    this.rules = rules;
    this.resolver = resolver;
    this.trayPort = trayPort;
  }

  AdvertisedUrlPolicy(boolean devMode, Resolver resolver) {
    this(new WorkerAddressRules(devMode, java.util.List.of()), resolver);
  }

  public void check(String advertisedUrl) {
    URI uri;
    try {
      uri = new URI(advertisedUrl);
    } catch (URISyntaxException e) {
      throw rejected("advertisedUrl is not a valid URL");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) {
      throw rejected("advertisedUrl must use http or https");
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw rejected("advertisedUrl has no host");
    }
    String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    if (!rules.devMode() && (bare.equalsIgnoreCase("localhost") || bare.toLowerCase(Locale.ROOT).endsWith(".localhost"))) {
      throw rejected("advertisedUrl must not point to localhost");
    }
    InetAddress[] addresses;
    try {
      addresses = resolver.resolve(bare);
    } catch (UnknownHostException e) {
      log.warn("advertisedUrl host {} does not resolve yet; accepting it", bare);
      return;
    }
    int port = uri.getPort() >= 0 ? uri.getPort() : scheme.equals("https") ? 443 : 80;
    int own = trayPort.getAsInt();
    for (InetAddress a : addresses) {
      if (own > 0 && port == own && (a.isLoopbackAddress() || a.isAnyLocalAddress())) {
        throw rejected("advertisedUrl must not point to Tray itself");
      }
      rules.refusal(a).ifPresent(why -> {
        throw rejected("advertisedUrl " + why);
      });
    }
  }

  private static ApiException rejected(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "advertised_url_rejected", message);
  }
}
