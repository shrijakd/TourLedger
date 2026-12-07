package com.tourledger.gateway.config;

import io.micrometer.common.KeyValue;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Every request gets an {@value #HEADER}: the client's, if it is a sane value, otherwise a new UUID. It is forwarded
 * to the service and returned to the client, so a support ticket ("it failed, id 3f2a...") leads straight to the logs.
 * A WebFilter (not a gateway filter) so that even 401/403/429 answers carry it.
 *
 * <p>Phase 6 (ADR-0019): the id is also an attribute of the request's server span ({@code correlation.id}), so the
 * trace of a ticket can be found in Tempo by the id the customer quotes. The trace itself travels downstream in
 * {@code traceparent}; the correlation id is the customer-facing handle on it.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationIdFilter implements WebFilter {

    static final String HEADER = "X-Correlation-Id";
    private static final Pattern SANE = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String sent = exchange.getRequest().getHeaders().getFirst(HEADER);
        String id = sent != null && SANE.matcher(sent).matches() ? sent : UUID.randomUUID().toString();
        exchange.getResponse().getHeaders().set(HEADER, id);
        ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                .ifPresent(context -> context.addHighCardinalityKeyValue(KeyValue.of("correlation.id", id)));
        return chain.filter(exchange.mutate().request(r -> r.headers(h -> h.set(HEADER, id))).build());
    }
}
