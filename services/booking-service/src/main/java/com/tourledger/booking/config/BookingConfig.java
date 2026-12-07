package com.tourledger.booking.config;

import com.tourledger.booking.adapter.out.calendar.CalendarProperties;
import com.tourledger.booking.adapter.out.supplier.SupplierClientProperties;
import com.tourledger.booking.application.saga.SagaSettings;
import com.tourledger.observability.TracingExecutors;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({SagaSettings.class, CalendarProperties.class, SupplierClientProperties.class})
class BookingConfig {

    /** Injected everywhere time matters (saga deadlines, leases) so tests can control it. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Saga runs are I/O bound (DB + supplier HTTP): one virtual thread per run, no pool sizing to tune.
     * Back-pressure comes from the poll batch size and the Resilience4j bulkheads, not from this executor.
     * Wrapped so a run stays in the trace of whatever kicked it: the booking request or the payment reply.
     */
    @Bean(destroyMethod = "shutdownNow")
    ExecutorService sagaExecutor() {
        return TracingExecutors.propagating(Executors.newVirtualThreadPerTaskExecutor());
    }

    @Bean
    OpenAPI bookingApi() {
        return new OpenAPI().info(new Info()
                .title("TourLedger Booking API")
                .version("v1")
                .description("Multi-city tour bookings. A booking is accepted (202) and then completed by a saga that "
                        + "holds and confirms every supplier line; poll GET /api/v1/bookings/{id} for the outcome."));
    }
}
