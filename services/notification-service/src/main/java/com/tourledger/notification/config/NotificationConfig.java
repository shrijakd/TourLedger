package com.tourledger.notification.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration
@EnableScheduling
class NotificationConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
