package io.github.rmansoor.tray.api;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;

/** Whether nobody on the network can read or change a request: it came over https, or from this machine. */
final class PrivateLink {

  private PrivateLink() {}

  static boolean of(HttpServletRequest request) {
    if (request.isSecure()) {
      return true;
    }
    try {
      return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress(); // an address, so nothing is looked up
    } catch (UnknownHostException e) {
      return false;
    }
  }
}
