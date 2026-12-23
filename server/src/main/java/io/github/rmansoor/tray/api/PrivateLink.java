package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.config.ServerRunProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.cloud.CloudPlatform;
import org.springframework.core.env.Environment;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;

/**
 * Whether nobody on the network can read or change a request: it came over https, or from this machine. A proxy that ends
 * https is believed only when {@code tray.server-runs.trusted-proxies} names it: anyone can send X-Forwarded-Proto. A
 * proxy on this machine that sends no header at all can't be told from a local caller.
 *
 * <p>Spring's own handling of forwarded headers believes every private address by default and hides who really called.
 * When it is on, no link counts as private.
 */
@Component
class PrivateLink {

  private static final Logger log = LoggerFactory.getLogger(PrivateLink.class);
  static final String HEADER = "X-Forwarded-Proto";
  /** Without {@link #HEADER} these still say that a proxy passed the call on, and then the caller isn't on this machine. */
  private static final List<String> SIGNS =
      List.of("Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Real-IP", "Via");
  private static final List<IpAddressMatcher> THIS_MACHINE =
      List.of(new IpAddressMatcher("127.0.0.0/8"), new IpAddressMatcher("::1"));

  private final List<IpAddressMatcher> proxies;
  private final boolean rewritten;

  PrivateLink(ServerRunProperties props, Environment env) {
    this.proxies = props.trustedProxies().stream().map(IpAddressMatcher::new).toList();
    String strategy = env.getProperty("server.forward-headers-strategy");
    CloudPlatform platform = CloudPlatform.getActive(env);
    this.rewritten = strategy == null ? platform != null && platform.isUsingForwardHeaders()
        : !strategy.equalsIgnoreCase("none");
    if (rewritten) {
      log.warn("Spring handles forwarded headers here (server.forward-headers-strategy), so Tray can't tell which calls "
          + "came over https, and there are no runs of the Pentaho Server. Set it to none, and name the proxy in "
          + "tray.server-runs.trusted-proxies");
    }
  }

  boolean of(HttpServletRequest request) {
    if (rewritten) {
      return false;
    }
    if (request.isSecure()) {
      return true;
    }
    List<String> sent = Collections.list(request.getHeaders(HEADER));
    String caller = request.getRemoteAddr();
    if (sent.isEmpty()) {
      return matches(THIS_MACHINE, caller) && SIGNS.stream().allMatch(name -> request.getHeader(name) == null);
    }
    // A proxy passed it on: exactly one value, which the proxy set itself.
    return sent.size() == 1 && sent.get(0).trim().equalsIgnoreCase("https") && matches(proxies, caller);
  }

  /**
   * The caller is on this machine and no proxy passed the call on: a loopback address, and none of the headers a
   * proxy adds. https doesn't count here; it says nothing about where the caller is.
   */
  boolean fromThisMachine(HttpServletRequest request) {
    return !rewritten && matches(THIS_MACHINE, request.getRemoteAddr()) && request.getHeader(HEADER) == null
        && SIGNS.stream().allMatch(name -> request.getHeader(name) == null);
  }

  private static boolean matches(List<IpAddressMatcher> addresses, String caller) {
    return addresses.stream().anyMatch(a -> a.matches(caller));
  }
}
