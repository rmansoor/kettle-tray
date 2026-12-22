package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.TrayProperties;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Which workers may get a job's parameter and variable values. They can be credentials, and Tray's signature doesn't
 * hide them, so they only travel over https or within this machine, unless {@code tray.dispatch.values-allow-http} is
 * true. A job without values can go to any worker.
 */
@Component
public class ValueTransport {

  private static final Logger log = LoggerFactory.getLogger(ValueTransport.class);
  public static final String PROBLEM = "has an http:// address, and the job has parameter or variable values: give the "
      + "worker https, or set tray.dispatch.values-allow-http=true";

  private final boolean allowHttp;

  public ValueTransport(TrayProperties props) {
    this.allowHttp = props.dispatch().valuesAllowHttp();
    if (allowHttp) {
      log.warn("tray.dispatch.values-allow-http is on: parameter and variable values go unencrypted to workers with an "
          + "http:// address, and anyone on that network path can read them");
    }
  }

  /** Why values can't go to this address, or null when they can. */
  public String problem(String advertisedUrl) {
    return allowHttp || isPrivate(advertisedUrl) ? null : PROBLEM;
  }

  /** https, or a loopback address. Of names only localhost counts; nothing is looked up. */
  public static boolean isPrivate(String url) {
    try {
      URI uri = URI.create(url);
      if ("https".equalsIgnoreCase(uri.getScheme())) {
        return true;
      }
      String host = uri.getHost().toLowerCase(Locale.ROOT);
      if (host.equals("localhost") || host.endsWith(".localhost")) {
        return true;
      }
      boolean address = host.startsWith("[") || host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
      return address && InetAddress.getByName(host).isLoopbackAddress();
    } catch (RuntimeException | UnknownHostException e) {
      return false;
    }
  }
}
