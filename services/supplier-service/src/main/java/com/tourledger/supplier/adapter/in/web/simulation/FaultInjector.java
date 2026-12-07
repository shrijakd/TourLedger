package com.tourledger.supplier.adapter.in.web.simulation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Wraps a supplier operation with configurable misbehaviour. Usage in a controller:
 * <pre>
 *   faults.beforeOperation(type);   // latency, clean outage, or slow response
 *   result = useCase.doIt();        // the real work, committed
 *   faults.afterOperation(type);    // maybe "lose" the response although the work is done
 * </pre>
 */
@Component
public class FaultInjector {

    private static final Logger log = LoggerFactory.getLogger(FaultInjector.class);

    private volatile SimulationSettings settings;

    public FaultInjector(SimulationSettings initial) {
        this.settings = initial;
    }

    public void beforeOperation(String supplierType) {
        FaultProfile p = settings.profileFor(supplierType);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (p.maxLatencyMs() > 0) {
            sleep(random.nextLong(p.minLatencyMs(), p.maxLatencyMs() + 1L));
        }
        if (random.nextDouble() < p.errorRate()) {
            throw new SimulatedSupplierFault("SIMULATED_OUTAGE");
        }
        if (random.nextDouble() < p.timeoutRate()) {
            log.debug("simulating slow response for {}", supplierType);
            sleep(settings.slowResponse().toMillis()); // then carries on: the work is done, just too late
        }
    }

    public void afterOperation(String supplierType) {
        if (ThreadLocalRandom.current().nextDouble() < settings.profileFor(supplierType).lostResponseRate()) {
            throw new SimulatedSupplierFault("SIMULATED_LOST_RESPONSE");
        }
    }

    public SimulationSettings settings() {
        return settings;
    }

    public void replace(SimulationSettings newSettings) {
        this.settings = newSettings;
        log.warn("fault injection updated: {}", newSettings);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Mapped to HTTP 503. The point: the caller cannot tell whether the operation happened. */
    public static class SimulatedSupplierFault extends RuntimeException {
        public SimulatedSupplierFault(String code) {
            super(code);
        }
    }
}
