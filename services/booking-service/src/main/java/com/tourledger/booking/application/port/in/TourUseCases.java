package com.tourledger.booking.application.port.in;

import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.Tour;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface TourUseCases {

    Tour create(CreateTourCommand command);

    Optional<Tour> get(TourId id);

    record CreateTourCommand(String code, String name, LocalDate startDate, LocalDate endDate,
                             List<SegmentSpec> segments) {
    }

    record SegmentSpec(String city, String countryCode, LocalDate startDate, LocalDate endDate) {
    }
}
