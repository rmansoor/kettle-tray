package io.github.rmansoor.tray.dial;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.registry.AdvertisedUrlPolicy;
import io.github.rmansoor.tray.registry.WorkerAddressRules;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.io.HttpClientResponseHandler;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The only way Tray connects to a worker (dispatch, log fetch, legacy status polling). Registration checks a worker's
 * address once ({@link AdvertisedUrlPolicy}), but DNS can change afterwards (rebinding) and a name may not have
 * resolved then. So every connection:
 * <ol>
 *   <li>resolves the host now; a name that doesn't resolve is refused;</li>
 *   <li>applies {@link WorkerAddressRules} to every address it resolves to; one bad address refuses the whole name;</li>
 *   <li>pins the checked address: the HTTP client's resolver answers only that host, with only that address, so the
 *       connection can't be re-resolved elsewhere. TLS still verifies the certificate against the host name;</li>
 *   <li>never follows redirects, never uses a proxy, and doesn't retry.</li>
 * </ol>
 */
@Component
public class WorkerDialer {

  private static final Logger log = LoggerFactory.getLogger(WorkerDialer.class);

  private final WorkerAddressRules rules;
  private final AdvertisedUrlPolicy.Resolver resolver;
  private final Duration connectTimeout;
  private final Duration readTimeout;

  @Autowired
  public WorkerDialer(WorkerAddressRules rules, TrayProperties props) {
    this(rules, InetAddress::getAllByName, props.workers().connectTimeout(), props.workers().readTimeout());
  }

  public WorkerDialer(WorkerAddressRules rules, AdvertisedUrlPolicy.Resolver resolver, Duration connectTimeout, Duration readTimeout) {
    this.rules = rules;
    this.resolver = resolver;
    this.connectTimeout = connectTimeout;
    this.readTimeout = readTimeout;
  }

  /** A worker's base URL with the one address Tray checked and will connect to. */
  public record WorkerTarget(URI baseUri, String host, InetAddress address) {

    /** {@code path} (e.g. {@code /kettle/status/?xml=Y}) under the worker's base URL. */
    public URI resolve(String path) {
      String base = baseUri.toString().replaceAll("/+$", "");
      return URI.create(base + (path.startsWith("/") ? path : "/" + path));
    }
  }

  /** Resolves and checks a worker's advertised URL now; throws {@link WorkerAddressRefused} when Tray may not dial it. */
  public WorkerTarget target(String advertisedUrl) {
    URI uri;
    try {
      uri = new URI(advertisedUrl);
    } catch (URISyntaxException | NullPointerException e) {
      throw new WorkerAddressRefused("the worker's address is not a valid URL");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) {
      throw new WorkerAddressRefused("the worker's address must use http or https");
    }
    if (uri.getHost() == null || uri.getHost().isBlank() || uri.getRawUserInfo() != null) {
      throw new WorkerAddressRefused("the worker's address must have a host and no user info");
    }
    String host = bare(uri.getHost());
    InetAddress[] addresses;
    try {
      addresses = resolver.resolve(host);
    } catch (UnknownHostException e) {
      throw new WorkerAddressRefused("the worker's host " + host + " does not resolve");
    }
    if (addresses == null || addresses.length == 0) {
      throw new WorkerAddressRefused("the worker's host " + host + " does not resolve");
    }
    for (InetAddress a : addresses) {
      Optional<String> why = rules.refusal(a);
      if (why.isPresent()) {
        log.warn("Refusing to connect to worker host {}: it resolves to {}, which {}", host, a.getHostAddress(), why.get());
        throw new WorkerAddressRefused("the worker's address " + why.get());
      }
    }
    return new WorkerTarget(uri, host, addresses[0]);
  }

  /**
   * Sends {@code request} to the pinned address of {@code target}. The request must be for the target's own host
   * (build its URI with {@link WorkerTarget#resolve}).
   */
  public <T> T execute(WorkerTarget target, ClassicHttpRequest request, HttpClientResponseHandler<T> handler) throws IOException {
    String requestHost;
    try {
      requestHost = request.getUri().getHost();
    } catch (URISyntaxException e) {
      throw new WorkerAddressRefused("the request URI is not valid");
    }
    if (requestHost == null || !bare(requestHost).equalsIgnoreCase(target.host())) {
      throw new WorkerAddressRefused("the request is not for the checked worker host " + target.host());
    }
    try (CloseableHttpClient client = pinnedClient(target)) {
      return client.execute(request, handler);
    }
  }

  private CloseableHttpClient pinnedClient(WorkerTarget target) {
    DnsResolver pinned = new DnsResolver() {
      @Override
      public InetAddress[] resolve(String host) throws UnknownHostException {
        if (bare(host).equalsIgnoreCase(target.host())) {
          return new InetAddress[] {target.address()};
        }
        throw new UnknownHostException(host + " is not the worker host this connection was checked for");
      }

      @Override
      public String resolveCanonicalHostname(String host) throws UnknownHostException {
        return resolve(host)[0].getHostName();
      }
    };
    PoolingHttpClientConnectionManager connections = PoolingHttpClientConnectionManagerBuilder.create()
        .setDnsResolver(pinned)
        .setDefaultConnectionConfig(ConnectionConfig.custom()
            .setConnectTimeout(Timeout.of(connectTimeout))
            .setSocketTimeout(Timeout.of(readTimeout))
            .build())
        .build();
    return HttpClients.custom()
        .setConnectionManager(connections)
        .setDefaultRequestConfig(RequestConfig.custom().setRedirectsEnabled(false).setResponseTimeout(Timeout.of(readTimeout)).build())
        .disableRedirectHandling()
        .disableAutomaticRetries()
        .disableCookieManagement()
        .build();
  }

  private static String bare(String host) {
    return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }

  /** Tray may not connect to this worker address now. */
  public static class WorkerAddressRefused extends RuntimeException {
    public WorkerAddressRefused(String message) {
      super(message);
    }
  }
}
