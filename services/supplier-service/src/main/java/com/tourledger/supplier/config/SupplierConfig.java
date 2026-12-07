package com.tourledger.supplier.config;

import com.tourledger.supplier.adapter.in.web.simulation.SimulationSettings;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(SimulationSettings.class)
class SupplierConfig {

    /** Injected everywhere "now" matters, so tests can control time (hold TTL, expiry). */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
