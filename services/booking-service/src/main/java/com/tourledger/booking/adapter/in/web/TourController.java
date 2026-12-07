package com.tourledger.booking.adapter.in.web;

import com.tourledger.booking.adapter.in.web.TourDtos.CreateTourRequest;
import com.tourledger.booking.adapter.in.web.TourDtos.TourResponse;
import com.tourledger.booking.application.port.in.TourUseCases;
import com.tourledger.booking.application.service.NotFoundException;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.Tour;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/tours")
@Tag(name = "Tours", description = "Multi-city tour definitions (city segments with country and dates)")
class TourController {

    private final TourUseCases tours;

    TourController(TourUseCases tours) {
        this.tours = tours;
    }

    @PostMapping
    @Operation(summary = "Create a tour", description = "Segments must be contiguous and inside the tour dates (422 otherwise).")
    ResponseEntity<TourResponse> create(@Valid @RequestBody CreateTourRequest request) {
        Tour tour = tours.create(request.toCommand());
        var location = ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}")
                .buildAndExpand(tour.id().value()).toUri();
        return ResponseEntity.created(location).body(TourResponse.from(tour));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a tour")
    TourResponse get(@PathVariable UUID id) {
        return tours.get(new TourId(id)).map(TourResponse::from)
                .orElseThrow(() -> new NotFoundException("tour " + id));
    }
}
