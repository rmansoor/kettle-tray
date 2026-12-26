package io.github.rmansoor.tray.security;

import io.github.rmansoor.tray.config.TrayProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

/**
 * Worker endpoints take the registration token; everything else under /api/v1 takes the admin token.
 * Only health (and its liveness and readiness groups) is open, for load balancers and Kubernetes probes.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http, TrayProperties props) throws Exception {
    http
        .csrf(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .addFilterBefore(new BearerTokenFilter(props), AnonymousAuthenticationFilter.class)
        .authorizeHttpRequests(a -> a
            .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
            .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
            // Legacy <masters> registration (CWDI-180) checks its own basic auth against tray.legacy.*.
            .requestMatchers(HttpMethod.POST, "/kettle/registerSlave", "/kettle/registerSlave/").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/v1/workers").hasRole(TrayRoles.WORKER)
            .requestMatchers(HttpMethod.PUT, "/api/v1/workers/*/heartbeat").hasRole(TrayRoles.WORKER)
            // CWDI-366: a worker downloads a plugin package its update needs (with its own secret, checked there)
            .requestMatchers(HttpMethod.GET, "/api/v1/workers/*/plugin-packages/*").hasRole(TrayRoles.WORKER)
            .requestMatchers(HttpMethod.DELETE, "/api/v1/workers/*").hasAnyRole(TrayRoles.WORKER, TrayRoles.ADMIN)
            // Draining (CWDI-181): admins any worker, a worker itself; resume and approve stay admin-only.
            .requestMatchers(HttpMethod.POST, "/api/v1/workers/*/drain").hasAnyRole(TrayRoles.WORKER, TrayRoles.ADMIN)
            // Jobs (CWDI-187): a submitter submits, reads one job and cancels it; listing the queue is admin-only.
            // Rows (CWDI-332): whoever may submit a transformation may read its rows, nobody else.
            .requestMatchers(HttpMethod.POST, "/api/v1/jobs", "/api/v1/jobs/*/cancel", "/api/v1/rows")
                .hasAnyRole(TrayRoles.SUBMITTER, TrayRoles.ADMIN)
            .requestMatchers(HttpMethod.GET, "/api/v1/jobs/by-run/*").hasRole(TrayRoles.SUBMITTER)
            // A preview's rows (CWDI-329): its submitter and admins, as for a log.
            .requestMatchers(HttpMethod.GET, "/api/v1/jobs/*", "/api/v1/jobs/*/attempts",
                "/api/v1/jobs/*/log", "/api/v1/jobs/*/rows")
                .hasAnyRole(TrayRoles.SUBMITTER, TrayRoles.ADMIN)
            // Run events (CWDI-209): workers push; admins and the submitting principal read.
            .requestMatchers(HttpMethod.POST, "/api/v1/runs/*/events").hasRole(TrayRoles.WORKER)
            .requestMatchers(HttpMethod.GET, "/api/v1/runs/*/events")
                .hasAnyRole(TrayRoles.SUBMITTER, TrayRoles.ADMIN)
            .requestMatchers("/api/v1/**").hasRole(TrayRoles.ADMIN)
            .anyRequest().denyAll())
        .exceptionHandling(e -> e
            .authenticationEntryPoint((req, res, ex) ->
                error(res, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized", "Missing or invalid bearer token."))
            .accessDeniedHandler((req, res, ex) ->
                error(res, HttpServletResponse.SC_FORBIDDEN, "forbidden", "This token can't call this endpoint.")));
    return http.build();
  }

  private static void error(HttpServletResponse res, int status, String code, String message) throws IOException {
    res.setStatus(status);
    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
    res.getWriter().write("{\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
  }
}
