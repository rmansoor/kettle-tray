package io.github.rmansoor.tray.config;

import io.github.rmansoor.tray.jobs.ValueTransport;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Runs of the Pentaho Server ({@code tray.server-runs.*}).
 *
 * @param servers submitter name -> the address its workers fetch pipelines from, e.g.
 *     {@code tray.server-runs.servers.studio-pipelines=https://pentaho.internal:8443/pentaho}. It is never taken from a
 *     job, so a job can't send a worker anywhere else. It must be https, or an address of this machine
 * @param giveUpAfter how long a run is tried while no worker can reach the Pentaho Server; then it fails
 * @param trustedProxies addresses or ranges of proxies in front of Tray that end https and set X-Forwarded-Proto
 *     themselves. Nobody else's header counts
 */
@ConfigurationProperties("tray.server-runs")
public record ServerRunProperties(Map<String, String> servers, @DefaultValue("15m") Duration giveUpAfter,
    @DefaultValue List<String> trustedProxies) {

  public ServerRunProperties {
    Map<String, String> checked = new TreeMap<>();
    if (servers != null) {
      servers.forEach((name, url) -> checked.put(name, check(name, url == null ? "" : url.trim())));
    }
    servers = Collections.unmodifiableMap(checked);
  }

  private static String check(String name, String url) {
    String setting = "tray.server-runs.servers." + name;
    if (name.equals("admin") || name.equals(TrayProperties.DEFAULT_SUBMITTER)) {
      throw new IllegalArgumentException(setting + ": a server needs a submit token of its own (tray.submitters.<name>)");
    }
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(setting + " isn't a valid address");
    }
    if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
        || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
      throw new IllegalArgumentException(setting + " must look like https://host:port/pentaho, without a login, ? or #");
    }
    if (!ValueTransport.isPrivate(url)) {
      throw new IllegalArgumentException(setting + " must be https, or an address of this machine");
    }
    return url.replaceAll("/+$", "");
  }
}
