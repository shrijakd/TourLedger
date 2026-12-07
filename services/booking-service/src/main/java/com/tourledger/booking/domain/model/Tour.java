package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.Ids.TourId;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A group tour itinerary: an ordered chain of city segments. Reference data for bookings; changes rarely.
 *
 * <p>Invariants: at least one segment; segments inside the tour dates; segments do not overlap except that one
 * segment's departure day may equal the next segment's arrival day (you leave Paris and arrive in Brussels the same day).
 */
public final class Tour {

    private final TourId id;
    private final String code;
    private final String name;
    private final LocalDate startDate;
    private final LocalDate endDate;
    private final List<CitySegment> segments;

    private Tour(TourId id, String code, String name, LocalDate startDate, LocalDate endDate, List<CitySegment> segments) {
        this.id = id;
        this.code = code;
        this.name = name;
        this.startDate = startDate;
        this.endDate = endDate;
        this.segments = segments;
    }

    public static Tour of(TourId id, String code, String name, LocalDate startDate, LocalDate endDate,
                          List<CitySegment> segments) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(startDate, "startDate");
        Objects.requireNonNull(endDate, "endDate");
        if (code == null || code.isBlank()) {
            throw new DomainRuleViolation("tour code must not be blank");
        }
        if (endDate.isBefore(startDate)) {
            throw new DomainRuleViolation("tour ends before it starts");
        }
        if (segments == null || segments.isEmpty()) {
            throw new DomainRuleViolation("a tour needs at least one city segment");
        }
        List<CitySegment> ordered = segments.stream().sorted(Comparator.comparing(CitySegment::startDate)).toList();
        CitySegment previous = null;
        for (CitySegment s : ordered) {
            if (s.startDate().isBefore(startDate) || s.endDate().isAfter(endDate)) {
                throw new DomainRuleViolation("segment %s lies outside the tour dates".formatted(s.city()));
            }
            if (previous != null && s.startDate().isBefore(previous.endDate())) {
                throw new DomainRuleViolation("segments %s and %s overlap".formatted(previous.city(), s.city()));
            }
            previous = s;
        }
        return new Tour(id, code, name, startDate, endDate, ordered);
    }

    public Optional<CitySegment> segment(SegmentId segmentId) {
        return segments.stream().filter(s -> s.id().equals(segmentId)).findFirst();
    }

    public TourId id() {
        return id;
    }

    public String code() {
        return code;
    }

    public String name() {
        return name;
    }

    public LocalDate startDate() {
        return startDate;
    }

    public LocalDate endDate() {
        return endDate;
    }

    public List<CitySegment> segments() {
        return segments;
    }
}
