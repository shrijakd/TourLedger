package com.tourledger.tools.invariants;

import com.tourledger.tools.invariants.Snapshot.Booking;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunStatisticsTest {

    @Test
    void completionPercentilesComeFromConfirmedBookingsOnly() {
        Instant t0 = Instant.parse("2026-12-07T10:00:00Z");
        List<Booking> bookings = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {                                   // created 0..9.9 s, confirmed after i*10 ms
            Instant created = t0.plusMillis(i * 100L);
            bookings.add(new Booking(UUID.randomUUID(), "CONFIRMED", "CAPTURED", null, 1, null, created,
                    created.plusMillis(i * 10L)));
        }
        bookings.add(new Booking(UUID.randomUUID(), "FAILED", "DECLINED", "PAYMENT_DECLINED: insufficient funds", 1,
                null, t0.plusSeconds(10), t0.plusSeconds(99)));

        RunStatistics stats = RunStatistics.of(bookings);

        assertThat(stats.bookings()).isEqualTo(101);
        assertThat(stats.byStatus()).isEqualTo(Map.of("CONFIRMED", 100L, "FAILED", 1L));
        assertThat(stats.failureReasons()).isEqualTo(Map.of("PAYMENT_DECLINED", 1L));
        assertThat(stats.completionMillis()).containsEntry("p50", 500L).containsEntry("p99", 990L)
                .containsEntry("max", 1000L);
        assertThat(stats.acceptedPerSecond()).isEqualTo(101 / 9.9, org.assertj.core.data.Offset.offset(0.1));
    }

    @Test
    void nearestRankPercentile() {
        long[] sorted = {10, 20, 30, 40};
        assertThat(RunStatistics.percentile(sorted, 50)).isEqualTo(20);
        assertThat(RunStatistics.percentile(sorted, 99)).isEqualTo(40);
        assertThat(RunStatistics.percentile(new long[] {7}, 1)).isEqualTo(7);
    }

    @Test
    void durationsAcceptShortAndIsoForms() {
        assertThat(CheckerOptions.duration("90s")).isEqualTo(Duration.ofSeconds(90));
        assertThat(CheckerOptions.duration("5m")).isEqualTo(Duration.ofMinutes(5));
        assertThat(CheckerOptions.duration("PT2M")).isEqualTo(Duration.ofMinutes(2));
        assertThatThrownBy(() -> CheckerOptions.parse(new String[] {"--bogus"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
