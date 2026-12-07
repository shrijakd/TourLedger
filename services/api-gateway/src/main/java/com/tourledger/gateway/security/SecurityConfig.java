package com.tourledger.gateway.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Coarse, route-level authorization at the edge. Fine-grained rules ("this booking is yours") stay in the services.
 * <ul>
 *   <li>{@code customer}: tours (read), own bookings (book, read, cancel);</li>
 *   <li>{@code ops}: everything a customer can do for any customer, plus payments, ledger reports, saga admin and
 *       creating tours.</li>
 * </ul>
 * Stateless: no session, no CSRF token (no cookies are used; the bearer token is the credential).
 */
@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    static final String CUSTOMER = "customer";
    static final String OPS = "ops";

    @Bean
    SecurityWebFilterChain edgeSecurity(ServerHttpSecurity http) {
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .authorizeExchange(auth -> auth
                        .pathMatchers("/actuator/health/**", "/actuator/info").permitAll()
                        // Scraped by Prometheus, which holds no Keycloak token. No customer data in it (ids are never
                        // metric tags, ADR-0019); the ingress routes only /api/** (Phase 8), so it is internal.
                        .pathMatchers("/actuator/prometheus").permitAll()
                        .pathMatchers("/actuator/**").hasRole(OPS)
                        .pathMatchers("/api/v1/admin/**", "/api/v1/payments/**", "/api/v1/ledger/**").hasRole(OPS)
                        .pathMatchers(HttpMethod.POST, "/api/v1/tours/**").hasRole(OPS)
                        .pathMatchers(HttpMethod.GET, "/api/v1/tours/**").hasAnyRole(CUSTOMER, OPS)
                        .pathMatchers("/api/v1/bookings/**").hasAnyRole(CUSTOMER, OPS)
                        .anyExchange().denyAll())          // a new route is closed until a rule opens it
                .oauth2ResourceServer(rs -> rs.jwt(jwt -> jwt.jwtAuthenticationConverter(keycloakRoles())))
                .build();
    }

    /**
     * Keycloak puts realm roles in {@code realm_access.roles}; Spring wants {@code ROLE_*} authorities. The principal
     * name is {@code preferred_username}: in this realm the username IS the customer (agency) id.
     */
    static Converter<Jwt, Mono<AbstractAuthenticationToken>> keycloakRoles() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setPrincipalClaimName(IdentityHeaders.CUSTOMER_CLAIM);
        converter.setJwtGrantedAuthoritiesConverter(SecurityConfig::realmRoles);
        return new ReactiveJwtAuthenticationConverterAdapter(converter);
    }

    static Collection<GrantedAuthority> realmRoles(Jwt jwt) {
        return roles(jwt).stream().<GrantedAuthority>map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList();
    }

    static List<String> roles(Jwt jwt) {
        Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
        if (realmAccess == null || !(realmAccess.get("roles") instanceof Collection<?> roles)) {
            return List.of();
        }
        return roles.stream().map(String::valueOf).filter(r -> r.equals(CUSTOMER) || r.equals(OPS)).sorted().toList();
    }
}
