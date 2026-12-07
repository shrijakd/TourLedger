package com.tourledger.supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.tourledger.supplier.TestcontainersConfiguration.MutableClock;
import com.tourledger.supplier.application.port.in.HoldUseCases;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end tests of the supplier API against a real Postgres (Testcontainers).
 * Every test uses its own product code and hold keys, so tests share one database without interfering.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.locations=classpath:db/migration",      // no demo seed
        "tourledger.simulation.defaults.min-latency-ms=0",
        "tourledger.simulation.defaults.max-latency-ms=0",
        "tourledger.supplier.expiry.enabled=false"             // tests drive expiry explicitly
})
@Import(TestcontainersConfiguration.class)
class SupplierApiIT {

    private static final String DATE = "2027-05-03";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private MutableClock clock;

    @Autowired
    private HoldUseCases holdUseCases;

    @AfterEach
    void healthySuppliers() {
        rest.put("/api/v1/admin/simulation", Map.of(
                "defaults", Map.of("minLatencyMs", 0, "maxLatencyMs", 0, "errorRate", 0, "timeoutRate", 0, "lostResponseRate", 0),
                "types", Map.of(), "slowResponse", "PT10S"));
    }

    @Test
    void probesAreUp() {
        assertThat(rest.getForObject("/actuator/health/readiness", String.class)).contains("\"UP\"");
    }

    @Test
    void holdIsIdempotentPerKey() {
        String product = seed(10);
        String key = newKey();

        ResponseEntity<JsonNode> first = putHold(key, product, 4);
        ResponseEntity<JsonNode> replay = putHold(key, product, 4);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getBody().get("status").asText()).isEqualTo("HELD");
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().get("holdId")).isEqualTo(first.getBody().get("holdId"));
        assertThat(inventory(product).get("held").asInt()).isEqualTo(4); // held once, not twice
    }

    @Test
    void sameKeyWithDifferentBodyIsRejectedAsClientBug() {
        String product = seed(10);
        String key = newKey();
        putHold(key, product, 1);

        assertThat(putHold(key, product, 2).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void soldOutAndUnknownProductsAreDefinitiveRejections() {
        String product = seed(2);

        JsonNode soldOut = putHold(newKey(), product, 3).getBody();
        JsonNode unknown = putHold(newKey(), "NO-SUCH-PRODUCT", 1).getBody();

        assertThat(soldOut.get("status").asText()).isEqualTo("REJECTED");
        assertThat(soldOut.get("rejectionReason").asText()).isEqualTo("SOLD_OUT");
        assertThat(unknown.get("rejectionReason").asText()).isEqualTo("PRODUCT_NOT_AVAILABLE");
    }

    @Test
    void confirmIsIdempotentAndMovesUnitsFromHeldToConfirmed() {
        String product = seed(10);
        String key = newKey();
        putHold(key, product, 3);

        JsonNode first = post("/api/v1/holds/" + key + "/confirm").getBody();
        JsonNode replay = post("/api/v1/holds/" + key + "/confirm").getBody();

        assertThat(first.get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(replay.get("confirmationRef")).isEqualTo(first.get("confirmationRef"));
        JsonNode inv = inventory(product);
        assertThat(inv.get("held").asInt()).isZero();
        assertThat(inv.get("confirmed").asInt()).isEqualTo(3);
    }

    @Test
    void releaseBeforeHoldLeavesTombstoneSoTheLateHoldReservesNothing() {
        String product = seed(10);
        String key = newKey();

        // The booking saga gave up on a hold whose request is still "in flight", and releases it first...
        assertThat(post("/api/v1/holds/" + key + "/release").getBody().get("status").asText()).isEqualTo("RELEASED");
        // ...then the delayed hold request finally arrives.
        ResponseEntity<JsonNode> late = putHold(key, product, 5);

        assertThat(late.getBody().get("status").asText()).isEqualTo("RELEASED");
        assertThat(inventory(product).get("held").asInt()).isZero();
    }

    @Test
    void expiredHoldCannotBeConfirmedAndItsInventoryComesBack() {
        String product = seed(10);
        String key = newKey();
        putHold(key, product, 6);

        clock.advance(Duration.ofMinutes(16)); // TTL is 15 minutes
        ResponseEntity<JsonNode> confirm = post("/api/v1/holds/" + key + "/confirm");

        assertThat(confirm.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(confirm.getBody().get("holdStatus").asText()).isEqualTo("EXPIRED");
        assertThat(inventory(product).get("held").asInt()).isZero();
    }

    @Test
    void sweeperExpiresForgottenHolds() {
        String product = seed(10);
        putHold(newKey(), product, 2);
        putHold(newKey(), product, 3);

        clock.advance(Duration.ofMinutes(16));
        holdUseCases.expireDueHolds(1000);

        assertThat(inventory(product).get("held").asInt()).isZero();
    }

    /**
     * 40 agents race for the last 10 rooms. Optimistic locking + retries must hand out exactly 10, never 11.
     * Clients behave like real ones: a 503 (contention) is retried with the SAME key.
     */
    @Test
    void concurrentHoldsNeverOverbook() throws Exception {
        String product = seed(10);
        List<Future<String>> outcomes = new ArrayList<>();
        // Platform threads on the client side: blocking HTTP clients can pin virtual-thread carriers on JDK 21.
        try (ExecutorService pool = Executors.newFixedThreadPool(40)) {
            for (int i = 0; i < 40; i++) {
                outcomes.add(pool.submit(() -> holdWithRetry(newKey(), product)));
            }
        }
        List<String> statuses = new ArrayList<>();
        for (Future<String> f : outcomes) {
            statuses.add(f.get());
        }

        assertThat(statuses).filteredOn("HELD"::equals).hasSize(10);
        assertThat(statuses).filteredOn("REJECTED"::equals).hasSize(30);
        JsonNode inv = inventory(product);
        assertThat(inv.get("held").asInt()).isEqualTo(10);
        assertThat(inv.get("available").asInt()).isZero();
    }

    /** The nastiest supplier failure: the hold is committed, but the caller receives an error. */
    @Test
    void lostResponseStillCreatedTheHoldAndARetryWithTheSameKeyRecoversIt() {
        String product = seed(10);
        String key = newKey();
        rest.put("/api/v1/admin/simulation", Map.of(
                "defaults", Map.of("minLatencyMs", 0, "maxLatencyMs", 0, "errorRate", 0, "timeoutRate", 0, "lostResponseRate", 0),
                "types", Map.of("GUIDE", Map.of("minLatencyMs", 0, "maxLatencyMs", 0, "errorRate", 0, "timeoutRate", 0, "lostResponseRate", 1.0)),
                "slowResponse", "PT10S"));

        ResponseEntity<JsonNode> lost = putHold(key, product, 2);
        assertThat(lost.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(rest.getForObject("/api/v1/holds/" + key, JsonNode.class).get("status").asText()).isEqualTo("HELD");

        healthySuppliers();
        ResponseEntity<JsonNode> retry = putHold(key, product, 2);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK); // replay, not a second hold
        assertThat(inventory(product).get("held").asInt()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ helpers

    private String holdWithRetry(String key, String product) throws InterruptedException {
        for (int attempt = 0; attempt < 20; attempt++) {
            ResponseEntity<JsonNode> r = putHold(key, product, 1);
            if (r.getStatusCode().is2xxSuccessful()) {
                return r.getBody().get("status").asText();
            }
            Thread.sleep(10);
        }
        return "GAVE_UP";
    }

    private String seed(int capacity) {
        String product = "P-" + UUID.randomUUID().toString().substring(0, 8);
        rest.put("/api/v1/inventory/GDE-TEST/{product}/{date}", Map.of("supplierType", "GUIDE", "capacity", capacity),
                product, DATE);
        return product;
    }

    private JsonNode inventory(String product) {
        return rest.getForObject("/api/v1/inventory/GDE-TEST/{product}/{date}", JsonNode.class, product, DATE);
    }

    private ResponseEntity<JsonNode> putHold(String key, String product, int quantity) {
        Map<String, Object> body = Map.of("supplierId", "GDE-TEST", "supplierType", "GUIDE", "productCode", product,
                "serviceDate", DATE, "quantity", quantity);
        return rest.exchange("/api/v1/holds/" + key, HttpMethod.PUT, new HttpEntity<>(body), JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String path) {
        return rest.exchange(path, HttpMethod.POST, HttpEntity.EMPTY, JsonNode.class);
    }

    private static String newKey() {
        return UUID.randomUUID() + ":" + UUID.randomUUID();
    }
}
