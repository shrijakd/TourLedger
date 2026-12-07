package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.Ids.TourId;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TourTest {

    private static final LocalDate D1 = LocalDate.of(2027, 5, 3);

    @Test
    void sameDayDepartureAndArrivalIsAllowedAndSegmentsAreOrdered() {
        CitySegment brussels = new CitySegment(SegmentId.newId(), "Brussels", "BE", D1.plusDays(3), D1.plusDays(5));
        CitySegment paris = new CitySegment(SegmentId.newId(), "Paris", "FR", D1, D1.plusDays(3));

        Tour tour = Tour.of(TourId.newId(), "T1", "Tour", D1, D1.plusDays(5), List.of(brussels, paris));

        assertThat(tour.segments()).extracting(CitySegment::city).containsExactly("Paris", "Brussels");
    }

    @Test
    void overlappingSegmentsAreRejected() {
        CitySegment paris = new CitySegment(SegmentId.newId(), "Paris", "FR", D1, D1.plusDays(3));
        CitySegment brussels = new CitySegment(SegmentId.newId(), "Brussels", "BE", D1.plusDays(2), D1.plusDays(5));

        assertThatThrownBy(() -> Tour.of(TourId.newId(), "T1", "Tour", D1, D1.plusDays(5), List.of(paris, brussels)))
                .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("overlap");
    }

    @Test
    void segmentOutsideTourDatesIsRejected() {
        CitySegment late = new CitySegment(SegmentId.newId(), "Paris", "FR", D1, D1.plusDays(9));

        assertThatThrownBy(() -> Tour.of(TourId.newId(), "T1", "Tour", D1, D1.plusDays(5), List.of(late)))
                .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("outside the tour dates");
    }

    @Test
    void countryCodeMustBeIsoAlpha2() {
        assertThatThrownBy(() -> new CitySegment(SegmentId.newId(), "Paris", "FRA", D1, D1))
                .isInstanceOf(DomainRuleViolation.class);
    }
}
