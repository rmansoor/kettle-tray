package io.github.rmansoor.tray.security;

import org.springframework.security.core.Authentication;

/** The two callers Tray knows: Carte workers and the Pentaho Server proxy. */
public final class TrayRoles {

  public static final String WORKER = "WORKER";
  public static final String ADMIN = "ADMIN";

  private TrayRoles() {}

  public static boolean isAdmin(Authentication auth) {
    return auth != null && auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_" + ADMIN));
  }
}
