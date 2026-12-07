package com.tourledger.gateway;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The edge end to end: JWT validation, role rules, identity propagation (and anti-spoofing), correlation ids, and the
 * Redis token bucket. Real Redis (Testcontainers); Keycloak's JWKS and the services are WireMock.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.gateway.rate-limit.writes.replenish-rate=1",
        "tourledger.gateway.rate-limit.writes.burst-capacity=3",
        "management.otlp.tracing.export.enabled=false"
})
@AutoConfigureWebTestClient
@AutoConfigureObservability
class GatewayIT extends GatewayTestSupport {

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:8.6-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        commonProperties(registry);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private WebTestClient client;

    @BeforeEach
    void backendAnswers() {
        backend.resetAll();
        backend.stubFor(any(urlPathMatching("/api/v1/.*")).willReturn(okJson("{\"ok\":true}")));
    }

    @Test
    void probesArePublicEverythingElseNeedsAToken() {
        client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        client.get().uri("/api/v1/bookings/" + UUID.randomUUID()).exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().exists("WWW-Authenticate")
                .expectHeader().exists("X-Correlation-Id");                  // even a 401 can be traced
        backend.verify(0, anyRequestedFor(urlPathMatching(".*")));
    }

    @Test
    void forgedExpiredOrForeignAudienceTokensAreRejected() {
        Instant later = Instant.now().plus(Duration.ofMinutes(5));
        List<String> bad = List.of(
                token(foreignKey, "agency-42", AUDIENCE, later, "customer"),                     // not signed by the realm
                token(signingKey, "agency-42", AUDIENCE, Instant.now().minusSeconds(120), "customer"),   // expired
                token(signingKey, "agency-42", "some-other-api", later, "customer"),             // not meant for us
                "not.a.jwt");
        bad.forEach(jwt -> client.get().uri("/api/v1/bookings").headers(h -> h.setBearerAuth(jwt)).exchange()
                .expectStatus().isUnauthorized());
        backend.verify(0, anyRequestedFor(urlPathMatching(".*")));
    }

    @Test
    void identityComesFromTheTokenNeverFromTheClientAndTheTokenStaysAtTheEdge() {
        String bookingId = UUID.randomUUID().toString();
        client.get().uri("/api/v1/bookings/" + bookingId)
                .headers(h -> {
                    h.setBearerAuth(token("agency-42", "customer", "offline_access"));
                    h.set("X-Customer-Id", "agency-7");        // spoofing attempt
                    h.set("X-User-Roles", "ops");
                    h.set("X-Correlation-Id", "support-ticket-4711");
                })
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Correlation-Id", "support-ticket-4711");

        backend.verify(getRequestedFor(urlEqualTo("/api/v1/bookings/" + bookingId))
                .withHeader("X-Customer-Id", equalTo("agency-42"))
                .withHeader("X-User-Roles", equalTo("customer"))           // only roles the services know
                .withHeader("X-Correlation-Id", equalTo("support-ticket-4711"))
                .withHeader("Authorization", absent()));
    }

    /** Phase 6 (ADR-0019): the gateway is a hop of the trace, not its end. */
    @Test
    void theTraceContinuesToTheServiceAndMetricsAreExposed() {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        client.get().uri("/api/v1/tours/" + UUID.randomUUID())
                .headers(h -> {
                    h.setBearerAuth(token("agency-42", "customer"));
                    h.set("traceparent", "00-" + traceId + "-a3ce929d0e0e4736-01");
                })
                .exchange().expectStatus().isOk();

        // same trace id, a span of the gateway as parent (not the client's span)
        backend.verify(getRequestedFor(urlPathMatching("/api/v1/tours/.*"))
                .withHeader("traceparent", matching("00-" + traceId + "-(?!a3ce929d0e0e4736)[0-9a-f]{16}-01")));

        client.get().uri("/actuator/prometheus").exchange().expectStatus().isOk()
                .expectBody(String.class).value(body -> assertThat(body)
                        .contains("http_server_requests_seconds_bucket")
                        .contains("application=\"api-gateway\"")
                        .containsPattern("tourledger_gateway_rate_limiter_redis_up\\{[^}]*} 1\\.0"));
    }

    @Test
    void aMissingOrInsaneCorrelationIdIsReplaced() {
        client.get().uri("/api/v1/tours/" + UUID.randomUUID())
                .headers(h -> {
                    h.setBearerAuth(token("agency-42", "customer"));
                    h.set("X-Correlation-Id", "<script>");
                })
                .exchange().expectStatus().isOk()
                .expectHeader().value("X-Correlation-Id", id -> assertThat(UUID.fromString(id)).isNotNull());
        backend.verify(getRequestedFor(urlPathMatching("/api/v1/tours/.*"))
                .withHeader("X-Correlation-Id", matching("[0-9a-f-]{36}")));
    }

    @Test
    void customersReachTheirApisOpsReachEverythingAndUnroutedPathsAreClosed() {
        String customer = token("agency-42", "customer");
        String ops = token("alice", "ops");

        client.get().uri("/api/v1/ledger/trial-balance").headers(h -> h.setBearerAuth(customer)).exchange()
                .expectStatus().isForbidden();
        client.get().uri("/api/v1/admin/sagas/needs-attention").headers(h -> h.setBearerAuth(customer)).exchange()
                .expectStatus().isForbidden();
        client.get().uri("/api/v1/payments/" + UUID.randomUUID()).headers(h -> h.setBearerAuth(customer)).exchange()
                .expectStatus().isForbidden();
        client.post().uri("/api/v1/tours").headers(h -> h.setBearerAuth(customer))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isForbidden();
        client.get().uri("/api/v1/suppliers").headers(h -> h.setBearerAuth(ops)).exchange()
                .expectStatus().isForbidden();                              // not routed: closed by default
        client.get().uri("/api/v1/bookings").headers(h -> h.setBearerAuth(token("nobody"))).exchange()
                .expectStatus().isForbidden();                              // valid token, no role

        // ops: the ledger is published under /api/v1/ledger and rewritten to the service's own paths
        client.get().uri("/api/v1/ledger/trial-balance?date=2026-12-06").headers(h -> h.setBearerAuth(ops)).exchange()
                .expectStatus().isOk();
        backend.verify(getRequestedFor(urlEqualTo("/api/v1/trial-balance?date=2026-12-06"))
                .withHeader("X-User-Roles", equalTo("ops")));
    }

    @Test
    void bookingWritesAreRateLimitedPerCustomer() {
        String greedy = token("agency-" + UUID.randomUUID(), "customer");
        List<HttpStatus> statuses = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            statuses.add((HttpStatus) client.post().uri("/api/v1/bookings").headers(h -> h.setBearerAuth(greedy))
                    .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                    .exchange().returnResult(Void.class).getStatus());
        }
        // burst 3 (+ at most a token or two refilled while the loop runs), then 429
        assertThat(statuses.subList(0, 3)).containsOnly(HttpStatus.OK);
        assertThat(statuses).contains(HttpStatus.TOO_MANY_REQUESTS);

        client.post().uri("/api/v1/bookings").headers(h -> h.setBearerAuth(greedy))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectHeader().exists("X-RateLimit-Remaining");

        // another customer has its own bucket; reads have their own, larger bucket
        client.post().uri("/api/v1/bookings").headers(h -> h.setBearerAuth(token("agency-" + UUID.randomUUID(), "customer")))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isOk();
        client.get().uri("/api/v1/bookings").headers(h -> h.setBearerAuth(greedy)).exchange()
                .expectStatus().isOk();
    }
}
