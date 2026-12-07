package com.tourledger.gateway.security;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Identity propagation to the services (ADR-0016).
 * <ol>
 *   <li>Every request first LOSES any {@value #CUSTOMER_HEADER} / {@value #ROLES_HEADER} a client sent: otherwise
 *       anyone could claim to be any customer.</li>
 *   <li>For a validated token, the gateway sets them from the JWT ({@code preferred_username}, realm roles).</li>
 *   <li>The {@code Authorization} header is removed: services never see tokens, so a compromised service cannot replay
 *       a customer's token elsewhere, and only one component has to get token validation right.</li>
 * </ol>
 */
@Component
class IdentityHeaders implements GlobalFilter, Ordered {

    static final String CUSTOMER_HEADER = "X-Customer-Id";
    static final String ROLES_HEADER = "X-User-Roles";
    static final String CUSTOMER_CLAIM = "preferred_username";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return exchange.getPrincipal()
                .filter(JwtAuthenticationToken.class::isInstance)
                .cast(JwtAuthenticationToken.class)
                .map(token -> withIdentity(exchange.getRequest(), token))
                .defaultIfEmpty(withIdentity(exchange.getRequest(), null))
                .flatMap(request -> chain.filter(exchange.mutate().request(request).build()));
    }

    private static ServerHttpRequest withIdentity(ServerHttpRequest request, JwtAuthenticationToken token) {
        return request.mutate().headers(h -> {
            h.remove(CUSTOMER_HEADER);
            h.remove(ROLES_HEADER);
            h.remove(HttpHeaders.AUTHORIZATION);
            if (token != null) {
                h.set(CUSTOMER_HEADER, token.getName());
                h.set(ROLES_HEADER, String.join(",", SecurityConfig.roles(token.getToken())));
            }
        }).build();
    }

    /** Early, so every later filter and the rate limiter already see the cleaned request. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
