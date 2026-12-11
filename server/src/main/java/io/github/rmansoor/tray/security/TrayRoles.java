package io.github.rmansoor.tray.security;

import org.springframework.security.core.Authentication;

/** The callers Tray knows: Carte workers, the Pentaho Server proxy (admin), and whatever submits jobs. */
public final class TrayRoles {

  public static final String WORKER = "WORKER";
  public static final String ADMIN = "ADMIN";
  public static final String SUBMITTER = "SUBMITTER";

  private TrayRoles() {}

  public static boolean isAdmin(Authentication auth) {
    return auth != null && auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_" + ADMIN));
  }
}
