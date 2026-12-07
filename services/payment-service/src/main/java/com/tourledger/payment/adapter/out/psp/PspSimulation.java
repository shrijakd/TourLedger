package com.tourledger.payment.adapter.out.psp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Current fault settings. Mutable at runtime (admin API, tests); reads are lock-free. */
@Component
public class PspSimulation {

    private volatile Settings settings;

    PspSimulation(@Value("${tourledger.payment.psp-simulator.error-rate:0}") double errorRate,
                  @Value("${tourledger.payment.psp-simulator.lost-response-rate:0}") double lostResponseRate,
                  @Value("${tourledger.payment.psp-simulator.latency:0ms}") Duration latency) {
        this.settings = new Settings(errorRate, lostResponseRate, latency);
    }

    public Settings current() {
        return settings;
    }

    public void update(Settings next) {
        this.settings = next;
    }

    boolean outage() {
        return roll(settings.errorRate());
    }

    boolean loseResponse() {
        return roll(settings.lostResponseRate());
    }

    void addLatency() {
        long millis = settings.latency().toMillis();
        if (millis > 0) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean roll(double rate) {
        return rate > 0 && ThreadLocalRandom.current().nextDouble() < rate;
    }

    public record Settings(double errorRate, double lostResponseRate, Duration latency) {
        public Settings {
            if (errorRate < 0 || errorRate > 1 || lostResponseRate < 0 || lostResponseRate > 1) {
                throw new IllegalArgumentException("rates must be between 0 and 1");
            }
            if (latency == null || latency.isNegative() || latency.compareTo(Duration.ofSeconds(30)) > 0) {
                throw new IllegalArgumentException("latency must be between 0 and 30s");
            }
        }
    }
}
