package com.tourledger.booking.adapter.in.web;

import com.tourledger.booking.application.port.in.TourUseCases.CreateTourCommand;
import com.tourledger.booking.application.port.in.TourUseCases.SegmentSpec;
import com.tourledger.booking.domain.model.CitySegment;
import com.tourledger.booking.domain.model.Tour;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

final class TourDtos {

    private TourDtos() {
    }

    record CreateTourRequest(@NotBlank @Size(max = 40) String code,
                             @NotBlank @Size(max = 200) String name,
                             @NotNull LocalDate startDate,
                             @NotNull LocalDate endDate,
                             @NotEmpty @Size(max = 30) List<@Valid SegmentRequest> segments) {

        CreateTourCommand toCommand() {
            return new CreateTourCommand(code, name, startDate, endDate,
                    segments.stream().map(s -> new SegmentSpec(s.city(), s.countryCode(), s.startDate(), s.endDate()))
                            .toList());
        }
    }

    record SegmentRequest(@NotBlank String city,
                          @NotBlank @Pattern(regexp = "[A-Z]{2}") String countryCode,
                          @NotNull LocalDate startDate,
                          @NotNull LocalDate endDate) {
    }

    record TourResponse(UUID id, String code, String name, LocalDate startDate, LocalDate endDate,
                        List<SegmentResponse> segments) {

        static TourResponse from(Tour t) {
            return new TourResponse(t.id().value(), t.code(), t.name(), t.startDate(), t.endDate(),
                    t.segments().stream().map(SegmentResponse::from).toList());
        }
    }

    record SegmentResponse(UUID id, String city, String countryCode, LocalDate startDate, LocalDate endDate) {

        static SegmentResponse from(CitySegment s) {
            return new SegmentResponse(s.id().value(), s.city(), s.countryCode(), s.startDate(), s.endDate());
        }
    }
}
