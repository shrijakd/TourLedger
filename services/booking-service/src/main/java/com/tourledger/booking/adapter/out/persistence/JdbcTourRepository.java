package com.tourledger.booking.adapter.out.persistence;

import com.tourledger.booking.application.port.out.TourRepository;
import com.tourledger.booking.domain.model.CitySegment;
import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.Tour;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class JdbcTourRepository implements TourRepository {

    private final JdbcClient jdbc;

    JdbcTourRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(Tour tour) {
        jdbc.sql("INSERT INTO tour (id, code, name, start_date, end_date) VALUES (:id, :code, :name, :start, :end)")
                .param("id", tour.id().value())
                .param("code", tour.code())
                .param("name", tour.name())
                .param("start", tour.startDate())
                .param("end", tour.endDate())
                .update();
        List<CitySegment> segments = tour.segments();
        for (int i = 0; i < segments.size(); i++) {
            CitySegment s = segments.get(i);
            jdbc.sql("""
                            INSERT INTO city_segment (id, tour_id, position, city, country_code, start_date, end_date)
                            VALUES (:id, :tourId, :position, :city, :country, :start, :end)
                            """)
                    .param("id", s.id().value())
                    .param("tourId", tour.id().value())
                    .param("position", i)
                    .param("city", s.city())
                    .param("country", s.countryCode())
                    .param("start", s.startDate())
                    .param("end", s.endDate())
                    .update();
        }
    }

    @Override
    public Optional<Tour> find(TourId id) {
        List<CitySegment> segments = jdbc.sql("SELECT * FROM city_segment WHERE tour_id = :id ORDER BY position")
                .param("id", id.value())
                .query((rs, i) -> new CitySegment(new SegmentId(rs.getObject("id", UUID.class)), rs.getString("city"),
                        rs.getString("country_code"), rs.getObject("start_date", LocalDate.class),
                        rs.getObject("end_date", LocalDate.class)))
                .list();
        return jdbc.sql("SELECT * FROM tour WHERE id = :id")
                .param("id", id.value())
                .query((rs, i) -> Tour.of(id, rs.getString("code"), rs.getString("name"),
                        rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class), segments))
                .optional();
    }
}
