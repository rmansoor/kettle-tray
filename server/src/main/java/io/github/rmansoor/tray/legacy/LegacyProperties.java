package io.github.rmansoor.tray.legacy;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The legacy {@code /kettle/registerSlave/} intake (CWDI-180), for PDI 9.x and 10.0 Cartes whose {@code <masters>}
 * entry points at Tray. Off unless both are set.
 *
 * @param username the user name in the Cartes' {@code <masters>} entry
 * @param password its password, as plain text (Tray compares it in constant time and never logs it)
 * @param pollInterval when set, Tray polls each legacy worker's {@code /kettle/status/?xml=Y} this often with the
 *     {@code tray.carte.*} account, so legacy workers get a state and figures; unset, they show what they registered.
 *     Polling stays off while {@code tray.workers.allowed-cidrs} is empty
 * @param pollAllowHttp lets the poll send the {@code tray.carte.*} login to {@code http://} workers, unencrypted. Off:
 *     only {@code https://} workers are polled with it
 */
@ConfigurationProperties("tray.legacy")
public record LegacyProperties(
    @DefaultValue("") String username, @DefaultValue("") String password, java.time.Duration pollInterval,
    @DefaultValue("false") boolean pollAllowHttp) {

  public boolean enabled() {
    return !username.isBlank() && !password.isBlank();
  }
}
