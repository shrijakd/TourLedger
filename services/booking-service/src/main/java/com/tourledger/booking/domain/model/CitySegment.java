package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.SegmentId;

import java.time.LocalDate;
import java.util.Objects;

/**
 * One city stop of a tour, e.g. "Paris, 3 nights". Services (hotel, guide, entrance...) are booked per segment.
 * {@code endDate} is the departure day, so a transfer on that day still belongs to this segment.
 */
public record CitySegment(SegmentId id, String city, String countryCode, LocalDate startDate, LocalDate endDate) {

    public CitySegment {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(startDate, "startDate");
        Objects.requireNonNull(endDate, "endDate");
        if (city == null || city.isBlank()) {
            throw new DomainRuleViolation("city must not be blank");
        }
        if (countryCode == null || !countryCode.matches("[A-Z]{2}")) {
            throw new DomainRuleViolation("countryCode must be ISO-3166 alpha-2 but was " + countryCode);
        }
        if (endDate.isBefore(startDate)) {
            throw new DomainRuleViolation("segment %s ends before it starts".formatted(city));
        }
    }

    public boolean covers(LocalDate date) {
        return !date.isBefore(startDate) && !date.isAfter(endDate);
    }
}
