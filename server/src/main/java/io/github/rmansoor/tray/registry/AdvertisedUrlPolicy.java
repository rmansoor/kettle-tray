package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.config.TrayProperties;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Checks the address a worker asks Tray to dial back. Tray calls that address with the cluster
 * service account, so a token holder must not be able to point it at Tray's own host or at a
 * link-local metadata service (SSRF). Outside dev mode Tray rejects non-http(s) URLs and any host
 * that is, or resolves to, a loopback, link-local or wildcard address. A name that doesn't resolve
 * yet is accepted, since DNS for a new pod can lag its first registration.
 */
@Component
public class AdvertisedUrlPolicy {

  private static final Logger log = LoggerFactory.getLogger(AdvertisedUrlPolicy.class);

  private final boolean devMode;
  private final Resolver resolver;

  /** Name lookup, replaceable in tests. */
  @FunctionalInterface
  public interface Resolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  @Autowired
  public AdvertisedUrlPolicy(TrayProperties props) {
    this(props.devMode(), InetAddress::getAllByName);
  }

  AdvertisedUrlPolicy(boolean devMode, Resolver resolver) {
    this.devMode = devMode;
    this.resolver = resolver;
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
    if (devMode) {
      return;
    }
    String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    if (bare.equalsIgnoreCase("localhost") || bare.toLowerCase(Locale.ROOT).endsWith(".localhost")) {
      throw rejected("advertisedUrl must not point to localhost");
    }
    InetAddress[] addresses;
    try {
      addresses = resolver.resolve(bare);
    } catch (UnknownHostException e) {
      log.warn("advertisedUrl host {} does not resolve yet; accepting it", bare);
      return;
    }
    for (InetAddress a : addresses) {
      if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()) {
        throw rejected("advertisedUrl must not point to a loopback, link-local or wildcard address");
      }
    }
  }

  private static ApiException rejected(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "advertised_url_rejected", message);
  }
}
