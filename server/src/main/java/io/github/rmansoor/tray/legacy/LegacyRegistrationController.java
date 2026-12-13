package io.github.rmansoor.tray.legacy;

import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /kettle/registerSlave/}: the call a PDI 9.x or 10.0 Carte makes to each {@code <masters>} entry at
 * start-up (CWDI-180). It carries a {@code SlaveServerDetection} XML and the master's Carte login as basic auth, and
 * expects Carte's {@code <webresult>} XML back. Off (404) unless {@code tray.legacy.username} and
 * {@code tray.legacy.password} are set.
 */
@RestController
class LegacyRegistrationController {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private final LegacyProperties props;
  private final RegistryService registry;

  LegacyRegistrationController(LegacyProperties props, RegistryService registry) {
    this.props = props;
    this.registry = registry;
  }

  @PostMapping({"/kettle/registerSlave", "/kettle/registerSlave/"})
  ResponseEntity<String> register(HttpServletRequest request) throws IOException {
    if (!props.enabled()) {
      return reply(HttpStatus.NOT_FOUND, false, "Tray's legacy registration is off (set tray.legacy.username and "
          + "tray.legacy.password).");
    }
    if (!authorized(request.getHeader(HttpHeaders.AUTHORIZATION))) {
      audit.warn("legacy register refused from {}: missing or wrong <masters> credentials", request.getRemoteAddr());
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
          .header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"Tray\"")
          .contentType(MediaType.TEXT_XML)
          .body(webResult(false, "unauthorized"));
    }
    byte[] body = readCapped(request.getInputStream());
    if (body == null) {
      return reply(HttpStatus.PAYLOAD_TOO_LARGE, false, "The registration is larger than "
          + SlaveServerDetection.MAX_BYTES + " bytes.");
    }
    SlaveServerDetection d;
    try {
      d = SlaveServerDetection.parse(body);
    } catch (IllegalArgumentException e) {
      return reply(HttpStatus.BAD_REQUEST, false, e.getMessage());
    }
    try {
      registry.registerLegacy(d.workerId(), d.name(), d.advertisedUrl());
    } catch (ApiException e) {
      return reply(e.status(), false, e.getMessage());
    }
    return reply(HttpStatus.OK, true, "Registered with Tray as " + d.workerId());
  }

  /** Basic auth against tray.legacy.*, compared in constant time. */
  private boolean authorized(String header) {
    if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
      return false;
    }
    String decoded;
    try {
      decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return false;
    }
    int colon = decoded.indexOf(':');
    if (colon < 0) {
      return false;
    }
    boolean user = MessageDigest.isEqual(decoded.substring(0, colon).getBytes(StandardCharsets.UTF_8),
        props.username().getBytes(StandardCharsets.UTF_8));
    boolean pass = MessageDigest.isEqual(decoded.substring(colon + 1).getBytes(StandardCharsets.UTF_8),
        props.password().getBytes(StandardCharsets.UTF_8));
    return user & pass;
  }

  /** The body, or null when it is over the limit. */
  private static byte[] readCapped(InputStream in) throws IOException {
    byte[] b = in.readNBytes(SlaveServerDetection.MAX_BYTES + 1);
    return b.length > SlaveServerDetection.MAX_BYTES ? null : b;
  }

  private static ResponseEntity<String> reply(HttpStatus status, boolean ok, String message) {
    return ResponseEntity.status(status).contentType(MediaType.TEXT_XML).body(webResult(ok, message));
  }

  /** Carte's WebResult: {@code <webresult><result>OK|ERROR</result><message>..</message><id/></webresult>}. */
  static String webResult(boolean ok, String message) {
    String m = message == null ? "" : message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<webresult><result>" + (ok ? "OK" : "ERROR")
        + "</result><message>" + m + "</message><id/></webresult>\n";
  }
}
