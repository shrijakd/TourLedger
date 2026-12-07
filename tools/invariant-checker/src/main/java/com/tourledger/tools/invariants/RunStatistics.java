package com.tourledger.tools.invariants;

import com.tourledger.tools.invariants.Snapshot.Booking;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * What the run did, from the databases' point of view (not the load generator's): bookings per status and failure
 * reason, accept rate over the run window, and the saga completion time of every confirmed booking
 * ({@code booking.updated_at - created_at}: the confirmation is the booking's last write).
 */
public record RunStatistics(int bookings, Map<String, Long> byStatus, Map<String, Long> failureReasons,
                            double acceptedPerSecond, Map<String, Long> completionMillis) {

    public static RunStatistics of(List<Booking> bookings) {
        Map<String, Long> byStatus = new TreeMap<>(bookings.stream()
                .collect(Collectors.groupingBy(Booking::status, Collectors.counting())));
        Map<String, Long> reasons = new TreeMap<>(bookings.stream().filter(b -> b.failureReason() != null)
                .collect(Collectors.groupingBy(b -> b.failureReason().split("[:(]")[0].trim(), Collectors.counting())));

        Instant first = bookings.stream().map(Booking::createdAt).filter(Objects::nonNull).min(Comparator.naturalOrder())
                .orElse(null);
        Instant last = bookings.stream().map(Booking::createdAt).filter(Objects::nonNull).max(Comparator.naturalOrder())
                .orElse(null);
        double window = first == null ? 0 : Duration.between(first, last).toMillis() / 1000.0;
        double rate = window > 0 ? bookings.size() / window : 0;

        long[] millis = bookings.stream().filter(b -> b.status().equals("CONFIRMED"))
                .mapToLong(b -> Duration.between(b.createdAt(), b.updatedAt()).toMillis()).sorted().toArray();
        Map<String, Long> completion = new TreeMap<>();
        if (millis.length > 0) {
            completion.put("p50", percentile(millis, 50));
            completion.put("p90", percentile(millis, 90));
            completion.put("p95", percentile(millis, 95));
            completion.put("p99", percentile(millis, 99));
            completion.put("max", millis[millis.length - 1]);
        }
        return new RunStatistics(bookings.size(), byStatus, reasons, Math.round(rate * 10) / 10.0, completion);
    }

    /** Nearest-rank percentile of sorted values. */
    static long percentile(long[] sorted, double p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        return sorted[Math.max(0, Math.min(sorted.length, rank) - 1)];
    }
}
