package com.tourledger.booking.application.service;

import com.tourledger.booking.application.port.in.TourUseCases;
import com.tourledger.booking.application.port.out.TourRepository;
import com.tourledger.booking.domain.model.CitySegment;
import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.Tour;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class TourService implements TourUseCases {

    private final TourRepository tours;

    public TourService(TourRepository tours) {
        this.tours = tours;
    }

    @Override
    @Transactional
    public Tour create(CreateTourCommand cmd) {
        Tour tour = Tour.of(TourId.newId(), cmd.code(), cmd.name(), cmd.startDate(), cmd.endDate(),
                cmd.segments().stream()
                        .map(s -> new CitySegment(SegmentId.newId(), s.city(), s.countryCode(), s.startDate(), s.endDate()))
                        .toList());
        tours.insert(tour);
        return tour;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Tour> get(TourId id) {
        return tours.find(id);
    }
}
