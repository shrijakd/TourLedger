package com.tourledger.booking.application.port.out;

import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.Tour;

import java.util.Optional;

public interface TourRepository {

    /** @throws org.springframework.dao.DuplicateKeyException if the tour code already exists */
    void insert(Tour tour);

    Optional<Tour> find(TourId id);
}
