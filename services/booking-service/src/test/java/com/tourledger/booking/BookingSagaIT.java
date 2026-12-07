package com.tourledger.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.tourledger.commands.payment.ChargeCustomer;
import com.tourledger.commands.payment.RefundPayment;
import com.tourledger.events.booking.BookingCancelled;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.booking.BookingFailed;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.StreamSupport;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The booking saga end to end: real Postgres and Kafka (Testcontainers), suppliers faked with WireMock so every
 * failure mode (5xx, timeouts, rejections, refused confirms) can be produced on demand, and payment-service faked by
 * {@link FakePaymentService} (captures, declines, refunds, duplicate replies, outages).
 *
 * <p>Runs with real tracing and the Prometheus registry ({@code @AutoConfigureObservability}, Phase 6), only the
 * OTLP export is off: every test also proves the instrumentation does not change behaviour.
 *
 * <p>Every test waits until its saga reaches a terminal or parked state, so no saga of one test is still talking to
 * WireMock when the next test resets it. Request counts are filtered by the test's own saga id.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.saga.poll-interval=200ms",
        "tourledger.saga.retry-base=100ms",
        "tourledger.saga.retry-max=500ms",
        "tourledger.supplier-client.read-timeout=500ms",
        "resilience4j.retry.configs.default.wait-duration=50ms",
        "tourledger.saga.compensation-max-attempts=3",
        "tourledger.saga.payment-reply-timeout=300ms",
        "tourledger.outbox.schema-registry-url=" + TestcontainersConfiguration.REGISTRY,
        "tourledger.kafka.partitions=1",
        "tourledger.kafka.replication-factor=1",
        "tourledger.kafka.blocking-retry-max-elapsed=2s",
        "management.otlp.tracing.export.enabled=false"
})
@AutoConfigureObservability
@Import(TestcontainersConfiguration.class)
class BookingSagaIT {

    private static final String TOUR = "7f3c0000-0000-4000-8000-000000000001";   // demo seed
    private static final String PARIS = "7f3c0000-0000-4000-8000-0000000000a1";
    private static final String BRUSSELS = "7f3c0000-0000-4000-8000-0000000000b1";
    private static final String HOLDS = "/api/v1/holds/.*";

    static final WireMockServer supplier = new WireMockServer(options().dynamicPort());

    static {
        supplier.start();
    }

    @DynamicPropertySource
    static void supplierUrl(DynamicPropertyRegistry registry) {
        registry.add("tourledger.supplier-client.base-url", supplier::baseUrl);
    }

    @AfterAll
    static void stopSupplier() {
        supplier.stop();
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private CircuitBreakerRegistry breakers;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private FakePaymentService payments;

    private final KafkaAvroDeserializer avro = new KafkaAvroDeserializer();

    {
        avro.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, TestcontainersConfiguration.REGISTRY,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    @BeforeEach
    void healthySupplier() {
        payments.setDown(false);
        supplier.resetAll();
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset); // a test's 503 storm must not leak
        supplier.stubFor(put(urlPathMatching(HOLDS)).atPriority(10)
                .willReturn(okJson(holdBody("HELD", null)).withStatus(201)));
        supplier.stubFor(post(urlPathMatching(HOLDS + "/confirm")).atPriority(10)
                .willReturn(okJson("{\"status\":\"CONFIRMED\",\"confirmationRef\":\"CNF-" + UUID.randomUUID() + "\"}")));
        supplier.stubFor(post(urlPathMatching(HOLDS + "/release")).atPriority(10)
                .willReturn(okJson("{\"status\":\"RELEASED\"}")));
    }

    @Test
    void probesAndOpenApiAreUp() {
        assertThat(rest.getForObject("/actuator/health/readiness", String.class)).contains("\"UP\"");
        assertThat(rest.getForObject("/v3/api-docs", String.class)).contains("/api/v1/bookings");
    }

    @Test
    void createsAndReadsTours() {
        String code = "T-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<JsonNode> created = rest.postForEntity("/api/v1/tours", Map.of(
                "code", code, "name", "Rome weekend", "startDate", "2027-06-04", "endDate", "2027-06-06",
                "segments", List.of(Map.of("city", "Rome", "countryCode", "IT",
                        "startDate", "2027-06-04", "endDate", "2027-06-06"))), JsonNode.class);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getLocation()).isNotNull();
        JsonNode fetched = rest.getForObject(created.getHeaders().getLocation(), JsonNode.class);
        assertThat(fetched.get("code").asText()).isEqualTo(code);
        assertThat(fetched.get("segments")).hasSize(1);

        ResponseEntity<JsonNode> invalid = rest.postForEntity("/api/v1/tours", Map.of(
                "code", code + "-X", "name", "Broken", "startDate", "2027-06-04", "endDate", "2027-06-05",
                "segments", List.of(Map.of("city", "Rome", "countryCode", "IT",
                        "startDate", "2027-06-04", "endDate", "2027-06-09"))), JsonNode.class);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void happyPathHoldsAndConfirmsEveryLineExactlyOnce() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();

        JsonNode booking = awaitStatus(bookingId, "CONFIRMED");

        assertThat(booking.at("/saga/status").asText()).isEqualTo("COMPLETED");
        assertThat(booking.at("/payment/status").asText()).isEqualTo("CAPTURED");
        assertThat(booking.get("lines")).allSatisfy(line -> {
            assertThat(line.get("status").asText()).isEqualTo("CONFIRMED");
            assertThat(line.get("supplierReference").asText()).startsWith("CNF-");
        });
        String sagaId = booking.at("/saga/sagaId").asText();
        assertThat(holdRequests(sagaId)).hasSize(3);
        supplier.verify(3, postRequestedFor(urlPathMatching(keyPrefix(sagaId) + ".*/confirm")));
        // the idempotency key sent to the supplier is <sagaId>:<lineId> (the ':' travels URL-encoded as %3A)
        assertThat(holdRequests(sagaId)).extracting(BookingSagaIT::decodedUrl)
                .containsExactlyInAnyOrderElementsOf(StreamSupport.stream(booking.get("lines").spliterator(), false)
                        .map(line -> "/api/v1/holds/" + sagaId + ":" + line.get("id").asText()).toList());

        List<SpecificRecord> events = outboxEvents(bookingId);
        assertThat(events).extracting(e -> e.getSchema().getName())
                .containsExactly("BookingRequested", "BookingConfirmed");
        BookingConfirmed confirmed = (BookingConfirmed) events.get(1);
        assertThat(confirmed.getMetadata().getCorrelationId()).isEqualTo(sagaId);
        assertThat(confirmed.getTotalSellPrice().getAmountMinor()).isEqualTo(390_000L);
        assertThat(confirmed.getPaymentId().toString()).isEqualTo(booking.at("/payment/paymentId").asText());
        assertThat(confirmed.getLines()).allSatisfy(l -> {
            assertThat(l.getSupplierReference()).startsWith("CNF-");
            assertThat(l.getSupplierCountry()).isIn("FR", "BE");
        });

        // exactly one charge, for the full sell price, with the deterministic key; it went out before any confirm
        List<SpecificRecord> commands = paymentCommands(bookingId);
        assertThat(commands).singleElement().isInstanceOfSatisfying(ChargeCustomer.class, charge -> {
            assertThat(charge.getIdempotencyKey()).isEqualTo(sagaId + ":charge");
            assertThat(charge.getAmount().getAmountMinor()).isEqualTo(390_000L);
            assertThat(charge.getPaymentMethodToken()).isEqualTo("tok_visa");
        });
    }

    @Test
    void declinedPaymentReleasesEveryHoldAndFailsTheBooking() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID(), "tok_decline_insufficient_funds")
                .getBody().get("bookingId").asText();
        JsonNode booking = awaitStatus(bookingId, "FAILED");

        assertThat(booking.at("/payment/status").asText()).isEqualTo("DECLINED");
        assertThat(booking.at("/payment/declineCode").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(booking.get("failureReason").asText()).startsWith("PAYMENT_DECLINED");
        assertThat(booking.get("lines")).allSatisfy(l -> assertThat(l.get("status").asText()).isEqualTo("RELEASED"));
        String sagaId = booking.at("/saga/sagaId").asText();
        assertThat(releaseRequests(sagaId)).hasSize(3);
        supplier.verify(0, postRequestedFor(urlPathMatching(keyPrefix(sagaId) + ".*/confirm")));
        // nothing was taken, so nothing is refunded
        assertThat(paymentCommands(bookingId)).extracting(c -> c.getSchema().getName()).containsExactly("ChargeCustomer");
        BookingFailed failed = (BookingFailed) outboxEvents(bookingId).getLast();
        assertThat(failed.getReasonCode()).isEqualTo("PAYMENT_DECLINED");
        assertThat(failed.getRefundedAmount()).isNull();
    }

    @Test
    void chargingWaitsForALateReplyInsteadOfGivingUp() {
        payments.setDown(true);
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();

        // the reply timeout (300ms) passes several times: the saga notes it, but never compensates or re-charges
        JsonNode waiting = await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> rest.getForObject("/api/v1/bookings/{id}", JsonNode.class, bookingId),
                        b -> "CHARGING".equals(b.at("/saga/status").asText()) && b.at("/saga/attempt").asInt() >= 2);
        assertThat(waiting.get("status").asText()).isEqualTo("PENDING");
        assertThat(waiting.at("/payment/status").asText()).isEqualTo("CHARGE_REQUESTED");
        assertThat(waiting.at("/saga/lastError").asText()).contains("no payment reply yet");
        assertThat(waiting.get("lines")).allSatisfy(l -> assertThat(l.get("status").asText()).isEqualTo("HELD"));
        assertThat(releaseRequests(waiting.at("/saga/sagaId").asText())).isEmpty();

        payments.setDown(false);   // payment-service comes back and answers the (single) command

        JsonNode booking = awaitStatus(bookingId, "CONFIRMED");
        assertThat(booking.at("/payment/status").asText()).isEqualTo("CAPTURED");
        assertThat(paymentCommands(bookingId)).hasSize(1);
    }

    @Test
    void poisonReplyIsDeadLetteredWithoutBlockingOtherBookings() {
        String key = UUID.randomUUID().toString();
        payments.sendRaw(key, "not avro".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        // replies behind the poison message on the same partition still flow
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();
        awaitStatus(bookingId, "CONFIRMED");

        JsonNode letters = await().atMost(Duration.ofSeconds(20)).until(
                () -> rest.getForObject("/api/v1/admin/dead-letters?status=PARKED&limit=50", JsonNode.class),
                l -> l.findValuesAsText("messageKey").contains(key));
        assertThat(letters.toString()).contains("PoisonMessageException").contains("tourledger.payment.events");
    }

    @Test
    void clientRetriesWithSameIdempotencyKeyGetTheSameBooking() {
        String key = "order-" + UUID.randomUUID();
        String product = "HTL-" + UUID.randomUUID();

        ResponseEntity<JsonNode> first = requestBooking(key, product);
        ResponseEntity<JsonNode> retry = requestBooking(key, product);
        ResponseEntity<JsonNode> reuse = requestBooking(key, "HTL-OTHER");

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(first.getHeaders().getLocation()).isNotNull();
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(retry.getBody().get("bookingId")).isEqualTo(first.getBody().get("bookingId"));
        assertThat(reuse.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        awaitStatus(first.getBody().get("bookingId").asText(), "CONFIRMED");
    }

    @Test
    void unknownHoldOutcomeIsRetriedWithTheSameKeyUntilTheSupplierAnswers() {
        String product = "HTL-" + UUID.randomUUID();
        // 4 x 503, then HELD: the first saga run exhausts its in-call retries (3) and parks the saga as UNKNOWN,
        // the recovery poller resumes it and the same key finally succeeds.
        String state = Scenario.STARTED;
        for (int i = 1; i <= 4; i++) {
            supplier.stubFor(holdOf(product).inScenario("flaky").whenScenarioStateIs(state)
                    .willReturn(aResponse().withStatus(503)).willSetStateTo("failed-" + i));
            state = "failed-" + i;
        }
        supplier.stubFor(holdOf(product).inScenario("flaky").whenScenarioStateIs(state)
                .willReturn(okJson(holdBody("HELD", null)).withStatus(201)));

        String bookingId = requestBooking(null, product).getBody().get("bookingId").asText();
        JsonNode booking = awaitStatus(bookingId, "CONFIRMED");

        String sagaId = booking.at("/saga/sagaId").asText();
        List<LoggedRequest> flaky = holdRequests(sagaId).stream()
                .filter(r -> r.getBodyAsString().contains(product)).toList();
        assertThat(flaky).hasSizeGreaterThanOrEqualTo(5);
        assertThat(flaky).extracting(LoggedRequest::getUrl).containsOnly(flaky.getFirst().getUrl());
        // > 3 calls = more than one saga run (in-call retries stop at 3): the poller resumed the parked saga
    }

    @Test
    void timeoutIsAnUnknownOutcomeNotARejection() {
        String product = "HTL-" + UUID.randomUUID();
        // First answer arrives after the 500ms read timeout (the "lost response" case): the hold may exist at the
        // supplier, so the client must retry with the same key, never treat it as a "no".
        supplier.stubFor(holdOf(product).inScenario("slow").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(okJson(holdBody("HELD", null)).withStatus(201).withFixedDelay(1500))
                .willSetStateTo("fast"));
        supplier.stubFor(holdOf(product).inScenario("slow").whenScenarioStateIs("fast")
                .willReturn(okJson(holdBody("HELD", null))));

        String bookingId = requestBooking(null, product).getBody().get("bookingId").asText();
        JsonNode booking = awaitStatus(bookingId, "CONFIRMED");

        List<LoggedRequest> calls = holdRequests(booking.at("/saga/sagaId").asText()).stream()
                .filter(r -> r.getBodyAsString().contains(product)).toList();
        assertThat(calls).hasSizeGreaterThanOrEqualTo(2);
        assertThat(calls).extracting(LoggedRequest::getUrl).containsOnly(calls.getFirst().getUrl());
    }

    @Test
    void definitiveRejectionReleasesEveryOtherLineThenFailsTheBooking() {
        String product = "HTL-" + UUID.randomUUID();
        supplier.stubFor(holdOf(product).willReturn(okJson(holdBody("REJECTED", "SOLD_OUT")).withStatus(201)));

        String bookingId = requestBooking(null, product).getBody().get("bookingId").asText();
        JsonNode booking = awaitStatus(bookingId, "FAILED");

        assertThat(booking.at("/saga/status").asText()).isEqualTo("COMPENSATED");
        assertThat(booking.get("failureReason").asText()).startsWith("SUPPLIER_REJECTED").contains("SOLD_OUT");
        assertThat(booking.get("lines")).extracting(l -> l.get("status").asText())
                .containsExactlyInAnyOrder("REJECTED", "RELEASED", "RELEASED");
        String sagaId = booking.at("/saga/sagaId").asText();
        // the two HELD lines are released (with their own hold keys); the rejected one holds nothing
        assertThat(releaseRequests(sagaId)).hasSize(2);
        supplier.verify(0, postRequestedFor(urlPathMatching(keyPrefix(sagaId) + ".*/confirm")));

        // outbox: BookingRequested, then BookingFailed, nothing in between
        List<SpecificRecord> events = outboxEvents(bookingId);
        assertThat(events).extracting(e -> e.getSchema().getName()).containsExactly("BookingRequested", "BookingFailed");
        BookingFailed failed = (BookingFailed) events.get(1);
        assertThat(failed.getReasonCode()).isEqualTo("SUPPLIER_REJECTED");
        assertThat(failed.getMetadata().getCorrelationId()).isEqualTo(sagaId);
    }

    @Test
    void refusedConfirmationReleasesEveryLine() {
        supplier.stubFor(post(urlPathMatching(HOLDS + "/confirm")).atPriority(1).willReturn(aResponse()
                .withStatus(409).withHeader("Content-Type", "application/problem+json")
                .withBody("{\"status\":409,\"holdStatus\":\"EXPIRED\"}")));

        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();
        JsonNode booking = awaitStatus(bookingId, "FAILED");

        assertThat(booking.get("failureReason").asText()).startsWith("SUPPLIER_CONFIRM_REFUSED").contains("HOLD_EXPIRED");
        assertThat(booking.get("lines")).allSatisfy(l -> assertThat(l.get("status").asText()).isEqualTo("RELEASED"));
        String sagaId = booking.at("/saga/sagaId").asText();
        assertThat(releaseRequests(sagaId)).hasSize(3);

        // the customer had already paid: compensation refunded the full amount before declaring FAILED
        assertThat(booking.at("/payment/status").asText()).isEqualTo("REFUNDED");
        List<SpecificRecord> commands = paymentCommands(bookingId);
        assertThat(commands).extracting(c -> c.getSchema().getName()).containsExactly("ChargeCustomer", "RefundPayment");
        RefundPayment refund = (RefundPayment) commands.get(1);
        assertThat(refund.getIdempotencyKey()).isEqualTo(sagaId + ":refund");
        assertThat(refund.getPaymentId().toString()).isEqualTo(booking.at("/payment/paymentId").asText());
        assertThat(refund.getReason()).isEqualTo("SUPPLIER_CONFIRM_REFUSED");
        BookingFailed failed = (BookingFailed) outboxEvents(bookingId).getLast();
        assertThat(failed.getRefundedAmount().getAmountMinor()).isEqualTo(390_000L);
    }

    @Test
    void releaseWithUnknownOutcomeIsRetriedUntilTheSupplierAnswers() {
        String product = "HTL-" + UUID.randomUUID();
        supplier.stubFor(holdOf(product).willReturn(okJson(holdBody("REJECTED", "SOLD_OUT")).withStatus(201)));
        // 7 x 503: more than one saga run can absorb (2 lines x 3 in-call attempts), so the saga must park the
        // compensation with UNKNOWN outcomes and resume it later, with the same keys.
        String state = Scenario.STARTED;
        for (int i = 1; i <= 7; i++) {
            supplier.stubFor(anyRelease().inScenario("flaky-release").whenScenarioStateIs(state)
                    .willReturn(aResponse().withStatus(503)).willSetStateTo("failed-" + i));
            state = "failed-" + i;
        }
        supplier.stubFor(anyRelease().inScenario("flaky-release").whenScenarioStateIs(state)
                .willReturn(okJson("{\"status\":\"RELEASED\"}")));

        String bookingId = requestBooking(null, product).getBody().get("bookingId").asText();
        JsonNode booking = awaitStatus(bookingId, "FAILED");

        assertThat(booking.at("/saga/status").asText()).isEqualTo("COMPENSATED");
        assertThat(releaseRequests(booking.at("/saga/sagaId").asText())).hasSizeGreaterThanOrEqualTo(9);
    }

    @Test
    void compensationThatKeepsFailingNeedsAttentionAndCanBeRetriedByAnOperator() {
        String product = "HTL-" + UUID.randomUUID();
        supplier.stubFor(holdOf(product).willReturn(okJson(holdBody("REJECTED", "SOLD_OUT")).withStatus(201)));
        supplier.stubFor(post(urlPathMatching(HOLDS + "/release")).atPriority(1).willReturn(aResponse().withStatus(503)));

        String bookingId = requestBooking(null, product).getBody().get("bookingId").asText();
        JsonNode parked = awaitSaga(bookingId, "NEEDS_ATTENTION");
        String sagaId = parked.at("/saga/sagaId").asText();

        assertThat(parked.get("status").asText()).isEqualTo("PENDING");   // never FAILED while lines may be held
        assertThat(rest.getForObject("/api/v1/admin/sagas/needs-attention", JsonNode.class).findValuesAsText("sagaId"))
                .contains(sagaId);

        // the supplier recovers, the operator retries
        supplier.resetAll();
        healthySupplier();
        ResponseEntity<JsonNode> retry = rest.postForEntity("/api/v1/admin/sagas/{id}/retry-compensation", null,
                JsonNode.class, sagaId);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(awaitStatus(bookingId, "FAILED").at("/saga/status").asText()).isEqualTo("COMPENSATED");
        assertThat(rest.postForEntity("/api/v1/admin/sagas/{id}/retry-compensation", null, String.class, sagaId)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void cancellationQuoteUsesEachSuppliersWorkingCalendar() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();
        awaitStatus(bookingId, "CONFIRMED");

        JsonNode quote = rest.getForObject("/api/v1/bookings/{id}/cancellation-quote?date=2027-04-30",
                JsonNode.class, bookingId);

        // hotel (FR, 3 working days before Mon 3 May): deadline Wed 28 Apr -> 50% of 2000.00
        // coach (FR, 1 working day before Tue 4 May): deadline Mon 3 May -> free
        // guide (BE, 2 working days before Fri 7 May; Thu 6 May is Ascension): deadline Tue 4 May -> free
        assertThat(quote.findValues("freeCancellationDeadline")).extracting(JsonNode::asText)
                .containsExactly("2027-04-28", "2027-05-03", "2027-05-04");
        assertThat(quote.at("/supplierPenalty/amount").asText()).isEqualTo("1000.00");
        assertThat(quote.at("/customerRefund/amount").asText()).isEqualTo("2900.00");
    }

    @Test
    void unknownBookingIs404AndInvalidRequestIs400() {
        assertThat(rest.getForEntity("/api/v1/bookings/{id}", String.class, UUID.randomUUID()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.postForEntity("/api/v1/bookings", Map.of("tourId", TOUR), String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------ Phase 5: customer cancellation

    @Test
    void customerCancellationRefundsTheQuoteReleasesEveryLineAndIsIdempotent() {
        // hotel: free cancellation ended long ago (365 working days before service) -> 50% of 2000.00 is owed
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID(), "tok_visa", 365).getBody()
                .get("bookingId").asText();
        String sagaId = awaitStatus(bookingId, "CONFIRMED").at("/saga/sagaId").asText();

        ResponseEntity<JsonNode> accepted = cancel(bookingId, "change of plans", null);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(accepted.getBody().at("/quote/supplierPenalty/amount").asText()).isEqualTo("1000.00");
        assertThat(accepted.getBody().at("/quote/customerRefund/amount").asText()).isEqualTo("2900.00");

        JsonNode cancelled = awaitStatus(bookingId, "CANCELLED");
        assertThat(cancelled.at("/saga/status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.at("/payment/status").asText()).isEqualTo("REFUNDED");
        assertThat(cancelled.at("/cancellation/reason").asText()).isEqualTo("change of plans");
        assertThat(cancelled.get("lines")).allSatisfy(l -> assertThat(l.get("status").asText()).isEqualTo("RELEASED"));
        // released with the SAME keys the lines were held with: the supplier knows exactly what to cancel
        assertThat(releaseRequests(sagaId)).extracting(BookingSagaIT::decodedUrl)
                .containsExactlyInAnyOrderElementsOf(StreamSupport.stream(cancelled.get("lines").spliterator(), false)
                        .map(l -> "/api/v1/holds/" + sagaId + ":" + l.get("id").asText() + "/release").toList());

        // a partial refund with its own key, then nothing more
        assertThat(paymentCommands(bookingId)).extracting(c -> c.getSchema().getName())
                .containsExactly("ChargeCustomer", "RefundPayment");
        RefundPayment refund = (RefundPayment) paymentCommands(bookingId).getLast();
        assertThat(refund.getIdempotencyKey()).isEqualTo(sagaId + ":cancel-refund");
        assertThat(refund.getAmount().getAmountMinor()).isEqualTo(290_000L);

        List<SpecificRecord> events = outboxEvents(bookingId);
        assertThat(events).extracting(e -> e.getSchema().getName())
                .containsExactly("BookingRequested", "BookingConfirmed", "BookingCancelled");
        BookingCancelled event = (BookingCancelled) events.getLast();
        assertThat(event.getCustomerRefund().getAmountMinor()).isEqualTo(290_000L);
        assertThat(event.getSupplierPenalty().getAmountMinor()).isEqualTo(100_000L);
        assertThat(event.getMetadata().getCorrelationId()).isEqualTo(sagaId);
        assertThat(event.getLines()).extracting(l -> l.getSupplierId() + "=" + l.getCost().getAmountMinor() + "/"
                        + l.getPenalty().getAmountMinor())
                .containsExactlyInAnyOrder("HTL-PAR-001=200000/100000", "BUS-FR-42=80000/0", "GDE-BRU-7=25000/0");

        // a retried request changes nothing
        ResponseEntity<JsonNode> again = cancel(bookingId, "change of plans", null);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(paymentCommands(bookingId)).hasSize(2);
    }

    @Test
    void onlyConfirmedBookingsCanBeCancelled() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID(), "tok_decline_do_not_honor")
                .getBody().get("bookingId").asText();
        awaitStatus(bookingId, "FAILED");

        ResponseEntity<JsonNode> response = cancel(bookingId, "too late", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(cancel(UUID.randomUUID().toString(), "x", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void cancellationWhoseReleaseKeepsFailingNeedsAttentionAndResumesAsACancellation() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();
        String sagaId = awaitStatus(bookingId, "CONFIRMED").at("/saga/sagaId").asText();
        supplier.stubFor(anyRelease().willReturn(aResponse().withStatus(503)));

        cancel(bookingId, "illness", null);
        // the refund completes on its own; the releases do not, so the saga ends up parked for a human
        JsonNode parked = await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> rest.getForObject("/api/v1/bookings/{id}", JsonNode.class, bookingId),
                        b -> "NEEDS_ATTENTION".equals(b.at("/saga/status").asText())
                                && "REFUNDED".equals(b.at("/payment/status").asText()));
        assertThat(parked.get("status").asText()).isEqualTo("CANCELLING");   // never CANCELLED while lines are held

        supplier.resetAll();
        healthySupplier();
        assertThat(rest.postForEntity("/api/v1/admin/sagas/{id}/retry-compensation", null, JsonNode.class, sagaId)
                .getBody().get("status").asText()).isEqualTo("CANCELLING");

        assertThat(awaitStatus(bookingId, "CANCELLED").at("/saga/status").asText()).isEqualTo("CANCELLED");
        assertThat(outboxEvents(bookingId).getLast()).isInstanceOf(BookingCancelled.class);
    }

    @Test
    void customersOnlySeeAndCancelTheirOwnBookings() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();
        awaitStatus(bookingId, "CONFIRMED");
        HttpHeaders owner = identity("agency-42", "customer");
        HttpHeaders stranger = identity("agency-7", "customer");
        HttpHeaders ops = identity("alice", "ops,customer");

        assertThat(get("/api/v1/bookings/" + bookingId, owner).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/bookings/" + bookingId, stranger).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/v1/bookings/" + bookingId, ops).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancel(bookingId, "not mine", stranger).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // the list is scoped to the caller, whatever customerId the client asks for
        assertThat(get("/api/v1/bookings?customerId=agency-42", stranger).getBody()).isEmpty();
        assertThat(get("/api/v1/bookings", owner).getBody().findValuesAsText("id")).contains(bookingId);
        assertThat(get("/api/v1/bookings?customerId=agency-42", ops).getBody().findValuesAsText("id")).contains(bookingId);

        // a customer token cannot book in someone else's name
        HttpHeaders asStranger = identity("agency-7", "customer");
        ResponseEntity<JsonNode> forbidden = rest.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(bookingBody("HTL-" + UUID.randomUUID(), "tok_visa", 3), asStranger), JsonNode.class);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ------------------------------------------------------------------ helpers

    // ------------------------------------------------------------------ Phase 6: observability (ADR-0019)

    @Test
    void oneTraceFollowsTheBookingThroughTheOutboxAndKafka() {
        String traceId = java.util.HexFormat.of().formatHex(java.nio.ByteBuffer.allocate(16)
                .putLong(ThreadLocalRandom.current().nextLong()).putLong(ThreadLocalRandom.current().nextLong()).array());
        String clientSpan = "00f067aa0ba902b7";
        HttpHeaders headers = new HttpHeaders();
        headers.set("traceparent", "00-" + traceId + "-" + clientSpan + "-01");
        headers.set("X-Correlation-Id", "it-trace-" + traceId.substring(0, 8));

        ResponseEntity<JsonNode> created = rest.postForEntity("/api/v1/bookings",
                new HttpEntity<>(bookingBody("HTL-" + UUID.randomUUID(), "tok_visa", 3), headers), JsonNode.class);
        assertThat(created.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("it-trace-" + traceId.substring(0, 8));
        String bookingId = created.getBody().get("bookingId").asText();
        awaitStatus(bookingId, "CONFIRMED");

        // BookingRequested: request thread. ChargeCustomer: saga run on the saga executor (context handed over).
        // BookingConfirmed: the run kicked by the payment reply, whose Kafka header carried the trace back in.
        Map<String, String> traceparents = new java.util.HashMap<>();
        jdbc.sql("SELECT event_type, traceparent FROM outbox WHERE aggregate_id = :id")
                .param("id", bookingId)
                .query((rs, i) -> traceparents.put(rs.getString(1), rs.getString(2)))
                .list();
        assertThat(traceparents).containsKeys("BookingRequested", "ChargeCustomer", "BookingConfirmed");
        assertThat(traceparents.values()).allSatisfy(tp -> assertThat(tp)
                .as("same trace, a span of ours (not the client's)")
                .matches("00-" + traceId + "-[0-9a-f]{16}-01")
                .doesNotContain(clientSpan));
        assertThat(traceparents.get("ChargeCustomer")).isNotEqualTo(traceparents.get("BookingRequested"));
    }

    @Test
    void exposesSagaMetricsForPrometheus() {
        String bookingId = requestBooking(null, "HTL-" + UUID.randomUUID()).getBody().get("bookingId").asText();
        awaitStatus(bookingId, "CONFIRMED");

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            String scrape = rest.getForObject("/actuator/prometheus", String.class);
            assertThat(scrape)
                    .containsPattern("tourledger_saga_outcomes_total\\{[^}]*outcome=\"COMPLETED\"")
                    .containsPattern("tourledger_saga_duration_seconds_bucket\\{[^}]*outcome=\"COMPLETED\"")
                    .containsPattern("tourledger_saga_step_seconds_count\\{[^}]*step=\"RESERVING\"")
                    .containsPattern("tourledger_sagas\\{[^}]*status=\"NEEDS_ATTENTION\"")
                    .contains("tourledger_sagas_oldest_pending_age_seconds", "tourledger_sagas_overdue_seconds")
                    .contains("tourledger_dead_letters_parked")
                    .containsPattern("http_client_requests_seconds_bucket\\{[^}]*uri=\"/api/v1/holds/\\{holdKey}\"")
                    .containsPattern("application=\"booking-service\"");
        });
    }

    private ResponseEntity<JsonNode> requestBooking(String idempotencyKey, String hotelProduct) {
        return requestBooking(idempotencyKey, hotelProduct, "tok_visa");
    }

    private ResponseEntity<JsonNode> requestBooking(String idempotencyKey, String hotelProduct, String token) {
        return requestBooking(idempotencyKey, hotelProduct, token, 3);
    }

    private ResponseEntity<JsonNode> requestBooking(String idempotencyKey, String hotelProduct, String token,
                                                    int hotelFreeCancellationDays) {
        HttpHeaders headers = new HttpHeaders();
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return rest.postForEntity("/api/v1/bookings",
                new HttpEntity<>(bookingBody(hotelProduct, token, hotelFreeCancellationDays), headers), JsonNode.class);
    }

    private static Map<String, Object> bookingBody(String hotelProduct, String token, int hotelFreeDays) {
        return Map.of(
                "tourId", TOUR,
                "customerId", "agency-42",
                "paymentMethodToken", token,
                "lines", List.of(
                        line(PARIS, "HOTEL", "HTL-PAR-001", hotelProduct, "2027-05-03", 20, "100.00", "130.00",
                                hotelFreeDays, 50),
                        line(PARIS, "COACH", "BUS-FR-42", "COACH-49", "2027-05-04", 1, "800.00", "1000.00", 1, 100),
                        line(BRUSSELS, "GUIDE", "GDE-BRU-7", "FULL-DAY-EN", "2027-05-07", 1, "250.00", "300.00", 2, 100)));
    }

    private ResponseEntity<JsonNode> cancel(String bookingId, String reason, HttpHeaders headers) {
        return rest.exchange("/api/v1/bookings/{id}/cancellation", HttpMethod.POST,
                new HttpEntity<>(Map.of("reason", reason), headers == null ? new HttpHeaders() : headers),
                JsonNode.class, bookingId);
    }

    private ResponseEntity<JsonNode> get(String path, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    /** What the gateway sets after validating a JWT (ADR-0016). */
    private static HttpHeaders identity(String customerId, String roles) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Customer-Id", customerId);
        headers.set("X-User-Roles", roles);
        return headers;
    }

    private static Map<String, Object> line(String segment, String type, String supplierId, String product,
                                            String date, int qty, String cost, String sell, int freeDays, int pct) {
        return Map.of("segmentId", segment, "supplierType", type, "supplierId", supplierId, "productCode", product,
                "serviceDate", date, "quantity", qty,
                "unitCost", Map.of("amount", cost, "currency", "EUR"),
                "unitSellPrice", Map.of("amount", sell, "currency", "EUR"),
                "cancellationPolicy", Map.of("freeCancellationWorkingDays", freeDays, "penaltyPercentAfterDeadline", pct));
    }

    private static MappingBuilder holdOf(String product) {
        return put(urlPathMatching(HOLDS)).atPriority(1)
                .withRequestBody(matchingJsonPath("$.productCode", equalTo(product)));
    }

    private static MappingBuilder anyRelease() {
        return post(urlPathMatching(HOLDS + "/release")).atPriority(1);
    }

    /** Booking events of one booking in commit order, decoded with the same (mock) Schema Registry the service used. */
    private List<SpecificRecord> outboxEvents(String bookingId) {
        return outbox(bookingId, "tourledger.booking.events");
    }

    /** Commands the saga sent to payment-service, in commit order. */
    private List<SpecificRecord> paymentCommands(String bookingId) {
        return outbox(bookingId, FakePaymentService.COMMANDS);
    }

    private List<SpecificRecord> outbox(String bookingId, String topic) {
        return jdbc.sql("""
                        SELECT payload FROM outbox WHERE aggregate_id = :id AND topic = :topic
                         ORDER BY created_at, event_type DESC
                        """)
                .param("id", bookingId)
                .param("topic", topic)
                .query((rs, i) -> (SpecificRecord) avro.deserialize(topic, rs.getBytes(1)))
                .list();
    }

    private static List<LoggedRequest> releaseRequests(String sagaId) {
        return supplier.findAll(postRequestedFor(urlPathMatching(keyPrefix(sagaId) + "[^/]+/release")));
    }

    private static String holdBody(String status, String reason) {
        return "{\"holdId\":\"" + UUID.randomUUID() + "\",\"status\":\"" + status + "\""
                + (reason == null ? "" : ",\"rejectionReason\":\"" + reason + "\"") + "}";
    }

    private static List<LoggedRequest> holdRequests(String sagaId) {
        return supplier.findAll(putRequestedFor(urlPathMatching(keyPrefix(sagaId) + "[^/]+")));
    }

    /** Path prefix of every hold key of one saga; matches ':' raw or URL-encoded. */
    private static String keyPrefix(String sagaId) {
        return "/api/v1/holds/" + sagaId + "(:|%3A)";
    }

    private static String decodedUrl(LoggedRequest request) {
        return URLDecoder.decode(request.getUrl(), StandardCharsets.UTF_8);
    }

    private JsonNode awaitStatus(String bookingId, String status) {
        return await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> rest.getForObject("/api/v1/bookings/{id}", JsonNode.class, bookingId),
                        b -> status.equals(b.get("status").asText()));
    }

    private JsonNode awaitSaga(String bookingId, String sagaStatus) {
        return await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> rest.getForObject("/api/v1/bookings/{id}", JsonNode.class, bookingId),
                        b -> sagaStatus.equals(b.at("/saga/status").asText()));
    }
}
