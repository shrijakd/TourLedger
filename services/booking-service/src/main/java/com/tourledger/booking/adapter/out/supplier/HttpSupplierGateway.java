package com.tourledger.booking.adapter.out.supplier;

import com.tourledger.booking.application.port.out.SupplierGateway;
import com.tourledger.booking.domain.model.SupplierType;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * HTTP adapter to supplier-service. Every call is decorated, outermost first:
 * <b>Retry → CircuitBreaker → Bulkhead → HTTP</b>, one instance set per supplier type ("supplier-HOTEL", ...).
 * <ul>
 *   <li><b>Bulkhead</b> caps concurrent calls per supplier type: a slow hotel API cannot use up every thread
 *       and starve bus and guide bookings.</li>
 *   <li><b>CircuitBreaker</b> stops calling a supplier that keeps failing; while open, calls fail fast and the
 *       saga parks with an UNKNOWN outcome until its next retry.</li>
 *   <li><b>Retry</b> (outermost, so every attempt is seen by the breaker) smooths over short blips with a few
 *       quick in-call retries. Long outages are handled by the saga's own backoff, not here.</li>
 * </ul>
 * Retrying is safe ONLY because every request carries the deterministic idempotency key in the URL.
 *
 * <h2>Mapping responses to outcomes</h2>
 * 2xx with a body = definitive answer. 4xx = definitive "no" (except 429). 5xx, 429, timeouts, connection errors,
 * open breaker, full bulkhead = UNKNOWN: the hold may or may not exist at the supplier.
 */
@Component
class HttpSupplierGateway implements SupplierGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpSupplierGateway.class);

    private final RestClient http;
    private final RetryRegistry retries;
    private final CircuitBreakerRegistry breakers;
    private final BulkheadRegistry bulkheads;

    HttpSupplierGateway(RestClient.Builder builder, SupplierClientProperties props, RetryRegistry retries,
                        CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads) {
        HttpClient jdk = HttpClient.newBuilder()
                .connectTimeout(props.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(props.readTimeout());
        this.http = builder.baseUrl(props.baseUrl()).requestFactory(factory).build();
        this.retries = retries;
        this.breakers = breakers;
        this.bulkheads = bulkheads;
    }

    @Override
    public HoldOutcome hold(String holdKey, HoldRequest request) {
        try {
            return decorated(request.supplierType(), () -> http.put()
                    .uri("/api/v1/holds/{holdKey}", holdKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new SupplierHoldRequest(request.supplierId(), request.supplierType().name(),
                            request.productCode(), request.serviceDate(), request.quantity()))
                    .exchange((req, res) -> {
                        HttpStatusCode status = res.getStatusCode();
                        failIfTransient(status, "hold " + holdKey);
                        if (status.is4xxClientError()) {
                            return new HoldOutcome.Rejected("INVALID_REQUEST_HTTP_" + status.value());
                        }
                        SupplierHoldResponse body = res.bodyTo(SupplierHoldResponse.class);
                        if (body == null || body.status() == null) {
                            throw new IOException("empty hold response for " + holdKey);
                        }
                        return switch (body.status()) {
                            case "HELD", "CONFIRMED" -> new HoldOutcome.Held(String.valueOf(body.holdId()));
                            case "REJECTED" -> new HoldOutcome.Rejected(body.rejectionReason());
                            default -> new HoldOutcome.Rejected("HOLD_" + body.status()); // RELEASED, EXPIRED
                        };
                    }));
        } catch (RuntimeException e) {
            log.debug("hold {} outcome unknown", holdKey, e);
            return new HoldOutcome.Unknown(describe(e));
        }
    }

    @Override
    public ConfirmOutcome confirm(String holdKey, SupplierType supplierType) {
        try {
            return decorated(supplierType, () -> http.post()
                    .uri("/api/v1/holds/{holdKey}/confirm", holdKey)
                    .exchange((req, res) -> {
                        HttpStatusCode status = res.getStatusCode();
                        failIfTransient(status, "confirm " + holdKey);
                        if (status.value() == 404) {
                            return new ConfirmOutcome.Refused("HOLD_NOT_FOUND");
                        }
                        if (status.value() == 409) {
                            // the hold is RELEASED / EXPIRED / REJECTED and can never be confirmed
                            Map<?, ?> problem = res.bodyTo(Map.class);
                            Object holdStatus = problem == null ? null : problem.get("holdStatus");
                            return new ConfirmOutcome.Refused("HOLD_" + (holdStatus == null ? "NOT_CONFIRMABLE" : holdStatus));
                        }
                        if (status.is4xxClientError()) {
                            return new ConfirmOutcome.Refused("CONFIRM_REFUSED_HTTP_" + status.value());
                        }
                        SupplierHoldResponse body = res.bodyTo(SupplierHoldResponse.class);
                        if (body == null || !"CONFIRMED".equals(body.status())) {
                            throw new IOException("unexpected confirm response for " + holdKey);
                        }
                        return new ConfirmOutcome.Confirmed(body.confirmationRef());
                    }));
        } catch (RuntimeException e) {
            log.debug("confirm {} outcome unknown", holdKey, e);
            return new ConfirmOutcome.Unknown(describe(e));
        }
    }

    @Override
    public ReleaseOutcome release(String holdKey, SupplierType supplierType) {
        try {
            return decorated(supplierType, () -> http.post()
                    .uri("/api/v1/holds/{holdKey}/release", holdKey)
                    .exchange((req, res) -> {
                        HttpStatusCode status = res.getStatusCode();
                        failIfTransient(status, "release " + holdKey);
                        if (status.is4xxClientError()) {
                            // A release can't be "refused": a 4xx means our request is broken. Treat it as unknown
                            // (keep retrying, then NEEDS_ATTENTION) rather than pretend the supplier holds nothing.
                            throw new IOException("release " + holdKey + " rejected with HTTP " + status.value());
                        }
                        SupplierHoldResponse body = res.bodyTo(SupplierHoldResponse.class);
                        // RELEASED, EXPIRED or REJECTED: in every case the supplier holds nothing for us any more
                        return new ReleaseOutcome.Released(body == null ? "RELEASED" : body.status());
                    }));
        } catch (RuntimeException e) {
            log.debug("release {} outcome unknown", holdKey, e);
            return new ReleaseOutcome.Unknown(describe(e));
        }
    }

    private <T> T decorated(SupplierType type, Supplier<T> call) {
        String name = "supplier-" + type.name();
        Supplier<T> withBulkhead = Bulkhead.decorateSupplier(bulkheads.bulkhead(name), call);
        Supplier<T> withBreaker = CircuitBreaker.decorateSupplier(breakers.circuitBreaker(name), withBulkhead);
        return Retry.decorateSupplier(retries.retry(name), withBreaker).get();
    }

    private static void failIfTransient(HttpStatusCode status, String what) {
        if (status.is5xxServerError() || status.value() == 429) {
            throw new SupplierUnavailableException(what + " -> HTTP " + status.value());
        }
    }

    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root == e ? e.getClass().getSimpleName() + ": " + e.getMessage()
                : e.getClass().getSimpleName() + " <- " + root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    record SupplierHoldRequest(String supplierId, String supplierType, String productCode, LocalDate serviceDate,
                               int quantity) {
    }

    record SupplierHoldResponse(String holdKey, UUID holdId, String status, String rejectionReason,
                                String confirmationRef) {
    }
}
