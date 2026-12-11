package io.github.rmansoor.tray.security;

import io.github.rmansoor.tray.config.TrayProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Turns {@code Authorization: Bearer <token>} into a WORKER (registration token) or ADMIN (admin
 * token) principal. Tokens are compared in constant time. A missing or unknown token leaves the
 * request anonymous, and the authorization rules answer 401.
 */
class BearerTokenFilter extends OncePerRequestFilter {

  private final byte[] registrationToken;
  private final byte[] adminToken;
  private final byte[] submitToken;

  BearerTokenFilter(TrayProperties props) {
    this.registrationToken = props.registrationToken().getBytes(StandardCharsets.UTF_8);
    this.adminToken = props.adminToken().getBytes(StandardCharsets.UTF_8);
    this.submitToken = props.submitToken().isEmpty() ? null : props.submitToken().getBytes(StandardCharsets.UTF_8);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String header = request.getHeader("Authorization");
    if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
      byte[] presented = header.substring(7).trim().getBytes(StandardCharsets.UTF_8);
      String role = MessageDigest.isEqual(presented, adminToken) ? TrayRoles.ADMIN
          : MessageDigest.isEqual(presented, registrationToken) ? TrayRoles.WORKER
          : submitToken != null && MessageDigest.isEqual(presented, submitToken) ? TrayRoles.SUBMITTER
          : null;
      if (role != null) {
        var auth = new UsernamePasswordAuthenticationToken(
            role.toLowerCase(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        SecurityContextHolder.getContext().setAuthentication(auth);
      }
    }
    chain.doFilter(request, response);
  }
}
