package io.github.rmansoor.tray.legacy;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The legacy {@code /kettle/registerSlave/} intake (CWDI-180), for PDI 9.x and 10.0 Cartes whose {@code <masters>}
 * entry points at Tray. Off unless both are set.
 *
 * @param username the user name in the Cartes' {@code <masters>} entry
 * @param password its password, as plain text (Tray compares it in constant time and never logs it)
 */
@ConfigurationProperties("tray.legacy")
public record LegacyProperties(@DefaultValue("") String username, @DefaultValue("") String password) {

  public boolean enabled() {
    return !username.isBlank() && !password.isBlank();
  }
}
