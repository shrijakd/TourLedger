package com.tourledger.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.tourledger.events.booking.BookingCancelled;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.booking.CancelledLine;
import com.tourledger.events.common.BookingLine;
import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import com.tourledger.events.common.SupplierType;
import com.tourledger.events.ledger.ReconciliationCompleted;
import com.tourledger.events.ledger.SupplierPayoutCompleted;
import com.tourledger.events.payment.PaymentCaptured;
import com.tourledger.events.payment.PaymentRefunded;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * ledger-service end to end on real Kafka and Postgres. Booking and payment events are produced as Avro exactly as
 * the other services publish them; payment-service's settlement report is served by WireMock.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.outbox.schema-registry-url=" + TestcontainersConfiguration.REGISTRY,
        "tourledger.kafka.partitions=1",
        "tourledger.kafka.replication-factor=1",
        "tourledger.ledger.retry.delay-ms=100",
        "tourledger.ledger.retry.max-delay-ms=500",
        "tourledger.ledger.jobs.enabled=false",
        "management.otlp.tracing.export.enabled=false"
})
@AutoConfigureObservability
@Import(TestcontainersConfiguration.class)
class LedgerIT {

    private static final String BOOKING_EVENTS = "tourledger.booking.events";
    private static final String PAYMENT_EVENTS = "tourledger.payment.events";
    private static final String LEDGER_EVENTS = "tourledger.ledger.events";
    private static final Duration WAIT = Duration.ofSeconds(20);

    static final WireMockServer payments = new WireMockServer(options().dynamicPort());

    static {
        payments.start();
    }

    @DynamicPropertySource
    static void paymentServiceUrl(DynamicPropertyRegistry registry) {
        registry.add("tourledger.ledger.payment-service.base-url", payments::baseUrl);
    }

    @AfterAll
    static void stopPayments() {
        payments.stop();
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private KafkaContainer kafka;

    private KafkaProducer<String, byte[]> producer;
    private final KafkaAvroSerializer serializer = new KafkaAvroSerializer();
    private final KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();

    @BeforeEach
    void setUp() {
        payments.resetAll();
        producer = new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all"), new StringSerializer(), new ByteArraySerializer());
        serializer.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, TestcontainersConfiguration.REGISTRY,
                AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicRecordNameStrategy.class.getName()),
                false);
        deserializer.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, TestcontainersConfiguration.REGISTRY,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    @AfterEach
    void tearDown() {
        producer.close();
    }

    @Test
    void probesAndOpenApiAreUp() {
        assertThat(rest.getForObject("/actuator/health/readiness", String.class)).contains("\"UP\"");
        assertThat(rest.getForObject("/v3/api-docs", String.class))
                .contains("/api/v1/accounts").contains("/api/v1/reconciliations").contains("/api/v1/payouts/run");
    }

    @Test
    void paidAndConfirmedBookingIsBookedOnceInBalancedEntries() {
        UUID booking = UUID.randomUUID();
        String hotel = "HTL-" + UUID.randomUUID();
        String coach = "BUS-" + UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        PaymentCaptured captured = captured(paymentId, booking, 1_000_00, "psp_" + UUID.randomUUID(), Instant.now());
        BookingConfirmed confirmed = confirmed(booking, 1_000_00, Instant.now(),
                line(hotel, "FR", 300_00), line(coach, "BE", 200_00), line(hotel, "FR", 100_00));

        send(PAYMENT_EVENTS, booking, captured);
        send(BOOKING_EVENTS, booking, confirmed);
        send(PAYMENT_EVENTS, booking, captured);                                   // redelivery
        send(BOOKING_EVENTS, booking, confirmed(booking, 1_000_00, Instant.now(),  // re-published, new eventId
                line(hotel, "FR", 300_00), line(coach, "BE", 200_00), line(hotel, "FR", 100_00)));

        await().atMost(WAIT).until(() -> entryCount(booking) == 2);
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).until(() -> entryCount(booking) == 2);

        JsonNode entries = rest.getForObject("/api/v1/journal-entries?bookingId=" + booking, JsonNode.class);
        Map<String, Integer> postingsByType = new java.util.HashMap<>();
        entries.forEach(e -> postingsByType.put(e.get("type").asText(), e.get("postings").size()));
        assertThat(postingsByType).containsEntry("PAYMENT_CAPTURED", 2).containsEntry("BOOKING_CONFIRMED", 6);

        // customer deposit in and out again (paid, then earned): zero for this booking
        assertThat(sumForBooking(booking, "2100")).isZero();
        assertThat(sumForBooking(booking, "1000")).isEqualTo(1_000_00);
        assertThat(sumForBooking(booking, "4000")).isEqualTo(-1_000_00);
        assertThat(supplierBalance(hotel)).isEqualTo(-400_00);   // credit: we owe the hotel 400
        assertThat(supplierBalance(coach)).isEqualTo(-200_00);

        JsonNode payables = rest.getForObject("/api/v1/payables", JsonNode.class);
        assertThat(payables.findParents("supplierId").stream()
                .filter(p -> p.get("supplierId").asText().equals(hotel))
                .map(p -> p.get("unpaidMinor").asLong() + "/" + p.get("country").asText()))
                .containsExactly("40000/FR");
        assertThat(rest.getForObject("/api/v1/trial-balance", JsonNode.class).get("EUR").asLong()).isZero();
    }

    @Test
    void refundTakesTheCashBackOut() {
        UUID booking = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        send(PAYMENT_EVENTS, booking, captured(paymentId, booking, 250_00, "psp_" + UUID.randomUUID(), Instant.now()));
        send(PAYMENT_EVENTS, booking, refunded(paymentId, booking, 250_00, "psp_rf_" + UUID.randomUUID(), Instant.now()));

        await().atMost(WAIT).until(() -> entryCount(booking) == 2);
        assertThat(sumForBooking(booking, "1000")).isZero();
        assertThat(sumForBooking(booking, "2100")).isZero();

        // Phase 6 (ADR-0019): booked facts are counted, the money checks are exposed for alerting
        await().atMost(WAIT).untilAsserted(() -> assertThat(rest.getForObject("/actuator/prometheus", String.class))
                .containsPattern("tourledger_ledger_events_total\\{[^}]*event=\"PaymentRefunded\"[^}]*result=\"RECORDED\"")
                .contains("tourledger_ledger_reconciliation_discrepancies", "tourledger_ledger_reconciliation_age_seconds",
                        "tourledger_dead_letters_parked")
                .containsPattern("spring_kafka_listener_seconds_count\\{"));
    }

    @Test
    void databaseRefusesUnbalancedAndRewrittenEntries() {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        UUID entry = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.sql("""
                    INSERT INTO journal_entry (id, source_key, entry_type, business_date, description)
                    VALUES (:id, :key, 'PAYMENT_CAPTURED', current_date, 'unbalanced')
                    """).param("id", entry).param("key", "test:" + entry).update();
            jdbc.sql("INSERT INTO posting (journal_entry_id, account_code, amount_minor, currency) VALUES (:id, '1000', 100, 'EUR')")
                    .param("id", entry).update();
            jdbc.sql("INSERT INTO posting (journal_entry_id, account_code, amount_minor, currency) VALUES (:id, '2100', -99, 'EUR')")
                    .param("id", entry).update();
        })).hasStackTraceContaining("does not balance");
        assertThat(jdbc.sql("SELECT count(*) FROM journal_entry WHERE id = :id").param("id", entry)
                .query(Long.class).single()).isZero();

        UUID booking = UUID.randomUUID();
        send(PAYMENT_EVENTS, booking, captured(UUID.randomUUID(), booking, 10_00, "psp_" + UUID.randomUUID(), Instant.now()));
        await().atMost(WAIT).until(() -> entryCount(booking) == 1);
        assertThatThrownBy(() -> jdbc.sql("UPDATE posting SET amount_minor = 1 WHERE journal_entry_id IN "
                + "(SELECT id FROM journal_entry WHERE booking_id = :b)").param("b", booking).update())
                .hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM journal_entry WHERE booking_id = :b").param("b", booking).update())
                .hasStackTraceContaining("append-only");
    }

    @Test
    void payoutsAreValueDatedOnTheSuppliersNextWorkingDay() {
        UUID booking = UUID.randomUUID();
        String french = "HTL-FR-" + UUID.randomUUID();
        String british = "GUIDE-GB-" + UUID.randomUUID();
        send(BOOKING_EVENTS, booking, confirmed(booking, 900_00, Instant.now(),
                line(french, "FR", 300_00), line(british, "GB", 150_00)));
        await().atMost(WAIT).until(() -> entryCount(booking) == 1);

        // Friday 25 December 2026: a French public holiday, an ordinary weekday for an unconfigured country
        JsonNode run = rest.postForObject("/api/v1/payouts/run?date=2026-12-25", null, JsonNode.class);
        Map<String, JsonNode> bySupplier = run.findParents("supplierId").stream()
                .filter(p -> p.get("supplierId").asText().equals(french) || p.get("supplierId").asText().equals(british))
                .collect(Collectors.toMap(p -> p.get("supplierId").asText(), p -> p));
        assertThat(bySupplier.get(french).get("valueDate").asText()).isEqualTo("2026-12-28");
        assertThat(bySupplier.get(french).get("amount").get("amountMinor").asLong()).isEqualTo(300_00);
        assertThat(bySupplier.get(british).get("valueDate").asText()).isEqualTo("2026-12-25");

        assertThat(supplierBalance(french)).isZero();   // payable settled: Dr 2000 / Cr 1000
        assertThat(supplierBalance(british)).isZero();

        List<SpecificRecord> events = outbox(french);
        assertThat(events).singleElement().isInstanceOfSatisfying(SupplierPayoutCompleted.class, p -> {
            assertThat(p.getBookingIds()).containsExactly(booking.toString());
            assertThat(p.getValueDate()).isEqualTo(LocalDate.parse("2026-12-28"));
        });

        JsonNode second = rest.postForObject("/api/v1/payouts/run?date=2026-12-28", null, JsonNode.class);
        assertThat(second.findValuesAsText("supplierId")).doesNotContain(french, british);   // nothing paid twice
    }

    @Test
    void reconciliationFindsWhatTheTwoSidesDisagreeOn() {
        Instant day = Instant.parse("2026-11-03T10:00:00Z");
        UUID booking = UUID.randomUUID();
        String ok = "psp_ok_" + UUID.randomUUID();
        String mismatch = "psp_mm_" + UUID.randomUUID();
        String ledgerOnly = "psp_lo_" + UUID.randomUUID();
        String pspOnly = "psp_po_" + UUID.randomUUID();
        String refund = "psp_rf_" + UUID.randomUUID();
        UUID refundedPayment = UUID.randomUUID();
        send(PAYMENT_EVENTS, booking, captured(refundedPayment, booking, 100_00, ok, day));
        send(PAYMENT_EVENTS, booking, captured(UUID.randomUUID(), booking, 200_00, mismatch, day));
        send(PAYMENT_EVENTS, booking, captured(UUID.randomUUID(), booking, 400_00, ledgerOnly, day));
        send(PAYMENT_EVENTS, booking, refunded(refundedPayment, booking, 100_00, refund, day));
        await().atMost(WAIT).until(() -> entryCount(booking) == 4);

        settlementReport("2026-11-03", settlementLine("CHARGE", ok, 100_00), settlementLine("CHARGE", mismatch, 250_00),
                settlementLine("CHARGE", pspOnly, 300_00), settlementLine("REFUND", refund, 100_00));

        JsonNode report = rest.postForObject("/api/v1/reconciliations?date=2026-11-03", null, JsonNode.class);
        assertThat(report.get("status").asText()).isEqualTo("DISCREPANCIES_FOUND");
        assertThat(report.get("discrepancies").findParents("type").stream()
                .map(d -> d.get("type").asText() + ":" + d.get("reference").asText()))
                .containsExactlyInAnyOrder("AMOUNT_MISMATCH:" + mismatch, "MISSING_IN_LEDGER:" + pspOnly,
                        "MISSING_IN_PAYMENTS:" + ledgerOnly);
        assertThat(report.get("trialBalance").get("EUR").asLong()).isZero();

        JsonNode stored = rest.getForObject("/api/v1/reconciliations/2026-11-03", JsonNode.class);
        assertThat(stored.get("runId")).isEqualTo(report.get("runId"));
        assertThat(outbox("2026-11-03")).singleElement().isInstanceOfSatisfying(ReconciliationCompleted.class,
                r -> assertThat(r.getDiscrepancyCount()).isEqualTo(3));
    }

    @Test
    void matchingDayIsBalancedAndAnUnreachableReportIsNeverCalledBalanced() {
        UUID booking = UUID.randomUUID();
        String ref = "psp_" + UUID.randomUUID();
        send(PAYMENT_EVENTS, booking, captured(UUID.randomUUID(), booking, 75_00, ref, Instant.parse("2026-11-04T23:59:59Z")));
        await().atMost(WAIT).until(() -> entryCount(booking) == 1);

        settlementReport("2026-11-04", settlementLine("CHARGE", ref, 75_00));
        JsonNode report = rest.postForObject("/api/v1/reconciliations?date=2026-11-04", null, JsonNode.class);
        assertThat(report.get("status").asText()).isEqualTo("BALANCED");

        payments.stubFor(get(urlPathEqualTo("/api/v1/reports/settlements")).withQueryParam("date", equalTo("2026-11-05"))
                .willReturn(aResponse().withStatus(503)));
        var failed = rest.postForEntity("/api/v1/reconciliations?date=2026-11-05", null, JsonNode.class);
        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(rest.getForEntity("/api/v1/reconciliations/2026-11-05", String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void poisonEventIsDeadLettered() {
        String key = "poison-" + UUID.randomUUID();
        producer.send(new ProducerRecord<>(PAYMENT_EVENTS, key, "not avro".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        producer.flush();
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT coalesce(error_class, '') FROM dead_letter WHERE message_key = :k")
                .param("k", key).query(String.class).list(), l -> l.size() == 1 && l.getFirst().contains("PoisonMessage"));
    }

    // ------------------------------------------------------------------ Phase 5: cancellations

    @Test
    void cancellationReversesRefundedRevenueAndReleasedCostsOnce() {
        UUID booking = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        String hotel = "HTL-" + UUID.randomUUID();
        String coach = "BUS-" + UUID.randomUUID();
        BookingLine hotelLine = line(hotel, "FR", 400_00);
        BookingLine coachLine = line(coach, "FR", 200_00);
        send(PAYMENT_EVENTS, booking, captured(paymentId, booking, 1_000_00, "psp_" + UUID.randomUUID(), Instant.now()));
        send(BOOKING_EVENTS, booking, confirmed(booking, 1_000_00, Instant.now(), hotelLine, coachLine));
        // the hotel keeps a 100.00 penalty, the coach was cancelled in time: the customer gets 900.00 back
        BookingCancelled cancelled = cancelled(booking, 900_00, 100_00,
                cancelledLine(hotelLine, 100_00), cancelledLine(coachLine, 0));
        send(BOOKING_EVENTS, booking, cancelled);
        send(BOOKING_EVENTS, booking, cancelled);                                        // redelivery
        send(PAYMENT_EVENTS, booking, refunded(paymentId, booking, 900_00, "psp_rf_" + UUID.randomUUID(), Instant.now()));

        await().atMost(WAIT).until(() -> entryCount(booking) == 4);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(4)).until(() -> entryCount(booking) == 4);

        assertThat(sumForBooking(booking, "2100")).isZero();             // nothing left on deposit
        assertThat(sumForBooking(booking, "1000")).isEqualTo(100_00);    // we keep the penalty...
        assertThat(sumForBooking(booking, "4000")).isEqualTo(-100_00);   // ...as revenue...
        assertThat(sumForBooking(booking, "5000")).isEqualTo(100_00);    // ...passed through to the hotel at cost
        assertThat(supplierBalance(hotel)).isEqualTo(-100_00);           // we still owe the hotel its penalty
        assertThat(supplierBalance(coach)).isZero();
        assertThat(rest.getForObject("/api/v1/trial-balance", JsonNode.class).get("EUR").asLong()).isZero();

        JsonNode run = rest.postForObject("/api/v1/payouts/run?date=2027-01-04", null, JsonNode.class);
        assertThat(run.findParents("supplierId").stream().filter(p -> p.get("supplierId").asText().equals(hotel))
                .map(p -> p.get("amount").get("amountMinor").asLong())).containsExactly(100_00L);
        assertThat(run.findValuesAsText("supplierId")).doesNotContain(coach);   // net zero: nothing to pay
    }

    @Test
    void cancellationAfterThePayoutIsSetOffAgainstTheSuppliersNextPayout() {
        String hotel = "HTL-" + UUID.randomUUID();
        UUID first = UUID.randomUUID();
        BookingLine firstLine = line(hotel, "FR", 300_00);
        send(BOOKING_EVENTS, first, confirmed(first, 450_00, Instant.now(), firstLine));
        await().atMost(WAIT).until(() -> entryCount(first) == 1);
        assertThat(paidTo(hotel, rest.postForObject("/api/v1/payouts/run?date=2027-01-05", null, JsonNode.class)))
                .containsExactly(300_00L);

        // cancelled in time after we already paid: the hotel now owes us 300.00
        send(BOOKING_EVENTS, first, cancelled(first, 450_00, 0, cancelledLine(firstLine, 0)));
        await().atMost(WAIT).until(() -> entryCount(first) == 2);
        assertThat(paidTo(hotel, rest.postForObject("/api/v1/payouts/run?date=2027-01-06", null, JsonNode.class)))
                .isEmpty();
        assertThat(rest.getForObject("/api/v1/payables", JsonNode.class).findParents("supplierId").stream()
                .filter(p -> p.get("supplierId").asText().equals(hotel)).map(p -> p.get("unpaidMinor").asLong()))
                .containsExactly(-300_00L);

        // the next booking with that hotel is paid net
        UUID second = UUID.randomUUID();
        send(BOOKING_EVENTS, second, confirmed(second, 750_00, Instant.now(), line(hotel, "FR", 500_00)));
        await().atMost(WAIT).until(() -> entryCount(second) == 1);
        assertThat(paidTo(hotel, rest.postForObject("/api/v1/payouts/run?date=2027-01-07", null, JsonNode.class)))
                .containsExactly(200_00L);
        assertThat(supplierBalance(hotel)).isZero();
    }

    @Test
    void cancellationBookedBeforeItsConfirmationStillBalances() {
        UUID booking = UUID.randomUUID();
        String guide = "GDE-" + UUID.randomUUID();
        BookingLine guideLine = line(guide, "BE", 250_00);
        // e.g. BookingConfirmed is waiting in a retry topic: every rule balances on its own, so order does not matter
        send(BOOKING_EVENTS, booking, cancelled(booking, 300_00, 0, cancelledLine(guideLine, 0)));
        await().atMost(WAIT).until(() -> entryCount(booking) == 1);
        assertThat(rest.getForObject("/api/v1/trial-balance", JsonNode.class).get("EUR").asLong()).isZero();

        send(BOOKING_EVENTS, booking, confirmed(booking, 300_00, Instant.now(), guideLine));
        await().atMost(WAIT).until(() -> entryCount(booking) == 2);
        assertThat(supplierBalance(guide)).isZero();
        assertThat(sumForBooking(booking, "4000")).isZero();
    }

    // ---------------------------------------------------------------------------------------------------------

    private static List<Long> paidTo(String supplier, JsonNode run) {
        return run.findParents("supplierId").stream().filter(p -> p.get("supplierId").asText().equals(supplier))
                .map(p -> p.get("amount").get("amountMinor").asLong()).toList();
    }

    private static CancelledLine cancelledLine(BookingLine line, long penaltyMinor) {
        return CancelledLine.newBuilder().setLineId(line.getLineId()).setSupplierId(line.getSupplierId())
                .setCost(line.getCost()).setPenalty(eur(penaltyMinor)).build();
    }

    private static BookingCancelled cancelled(UUID booking, long refundMinor, long penaltyMinor, CancelledLine... lines) {
        return BookingCancelled.newBuilder().setMetadata(metadata("BookingCancelled", Instant.now()))
                .setBookingId(booking).setCustomerId("agency-42").setReason("test")
                .setSupplierPenalty(eur(penaltyMinor)).setCustomerRefund(eur(refundMinor))
                .setCancellationDate(LocalDate.now()).setLines(List.of(lines)).build();
    }

    private static EventMetadata metadata(String type, Instant occurredAt) {
        return EventMetadata.newBuilder().setEventId(UUID.randomUUID()).setEventType(type).setOccurredAt(occurredAt)
                .setProducer("test").setCorrelationId(UUID.randomUUID().toString()).build();
    }

    private static Money eur(long minor) {
        return Money.newBuilder().setAmountMinor(minor).setCurrency("EUR").build();
    }

    private static PaymentCaptured captured(UUID paymentId, UUID booking, long minor, String psp, Instant at) {
        return PaymentCaptured.newBuilder().setMetadata(metadata("PaymentCaptured", at)).setPaymentId(paymentId)
                .setBookingId(booking).setCustomerId("agency-42").setAmount(eur(minor)).setPspReference(psp).build();
    }

    private static PaymentRefunded refunded(UUID paymentId, UUID booking, long minor, String psp, Instant at) {
        return PaymentRefunded.newBuilder().setMetadata(metadata("PaymentRefunded", at)).setRefundId(UUID.randomUUID())
                .setPaymentId(paymentId).setBookingId(booking).setAmount(eur(minor)).setPspReference(psp).build();
    }

    private static BookingLine line(String supplier, String country, long costMinor) {
        return BookingLine.newBuilder().setLineId(UUID.randomUUID()).setSegmentId(UUID.randomUUID())
                .setSupplierType(SupplierType.HOTEL).setSupplierId(supplier).setProductCode("P-1")
                .setServiceDate(LocalDate.parse("2027-05-10")).setQuantity(1).setCost(eur(costMinor))
                .setSellPrice(eur(costMinor * 2)).setSupplierCountry(country).build();
    }

    private static BookingConfirmed confirmed(UUID booking, long sellMinor, Instant at, BookingLine... lines) {
        long cost = Arrays.stream(lines).mapToLong(l -> l.getCost().getAmountMinor()).sum();
        return BookingConfirmed.newBuilder().setMetadata(metadata("BookingConfirmed", at)).setBookingId(booking)
                .setTourId(UUID.randomUUID()).setCustomerId("agency-42").setPaymentId(UUID.randomUUID())
                .setLines(List.of(lines)).setTotalSellPrice(eur(sellMinor)).setTotalCost(eur(cost)).build();
    }

    private void send(String topic, UUID booking, SpecificRecord event) {
        producer.send(new ProducerRecord<>(topic, booking.toString(), serializer.serialize(topic, event)));
        producer.flush();
    }

    private static String settlementLine(String type, String psp, long minor) {
        return """
                {"type":"%s","id":"%s","pspReference":"%s","amountMinor":%d,"currency":"EUR"}"""
                .formatted(type, UUID.randomUUID(), psp, minor);
    }

    private void settlementReport(String date, String... lines) {
        payments.stubFor(get(urlPathEqualTo("/api/v1/reports/settlements")).withQueryParam("date", equalTo(date))
                .willReturn(okJson("{\"date\":\"" + date + "\",\"lines\":[" + String.join(",", lines) + "]}")));
    }

    private long entryCount(UUID booking) {
        return jdbc.sql("SELECT count(*) FROM journal_entry WHERE booking_id = :b").param("b", booking)
                .query(Long.class).single();
    }

    private long sumForBooking(UUID booking, String account) {
        return jdbc.sql("""
                        SELECT coalesce(sum(p.amount_minor), 0) FROM posting p JOIN journal_entry e ON e.id = p.journal_entry_id
                         WHERE e.booking_id = :b AND p.account_code = :a
                        """).param("b", booking).param("a", account).query(Long.class).single();
    }

    private long supplierBalance(String supplier) {
        return jdbc.sql("SELECT coalesce(sum(amount_minor), 0) FROM posting WHERE account_code = '2000' AND supplier_id = :s")
                .param("s", supplier).query(Long.class).single();
    }

    private List<SpecificRecord> outbox(String aggregateId) {
        return jdbc.sql("SELECT payload FROM outbox WHERE aggregate_id = :id AND topic = :topic ORDER BY created_at")
                .param("id", aggregateId).param("topic", LEDGER_EVENTS)
                .query((rs, i) -> (SpecificRecord) deserializer.deserialize(LEDGER_EVENTS, rs.getBytes("payload")))
                .list();
    }
}
