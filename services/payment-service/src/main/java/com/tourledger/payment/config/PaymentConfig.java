package com.tourledger.payment.config;

import com.tourledger.payment.application.service.ProcessingSettings;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

/** @EnableAsync: the after-commit kick runs on Boot's task executor, which uses virtual threads here. */
@Configuration
@EnableScheduling
@EnableAsync
@EnableConfigurationProperties(ProcessingSettings.class)
class PaymentConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
