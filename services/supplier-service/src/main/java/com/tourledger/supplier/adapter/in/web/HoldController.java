package com.tourledger.supplier.adapter.in.web;

import com.tourledger.supplier.adapter.in.web.HoldDtos.HoldRequest;
import com.tourledger.supplier.adapter.in.web.HoldDtos.HoldResponse;
import com.tourledger.supplier.adapter.in.web.simulation.FaultInjector;
import com.tourledger.supplier.application.port.in.HoldUseCases;
import com.tourledger.supplier.application.port.in.HoldUseCases.PlaceHoldCommand;
import com.tourledger.supplier.application.service.HoldNotFoundException;
import com.tourledger.supplier.domain.model.Hold;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/holds")
@Validated
@Tag(name = "Holds", description = "Idempotent supplier holds keyed by the caller's idempotency key")
class HoldController {

    static final String KEY_PATTERN = "[A-Za-z0-9:_\\-]{1,160}";

    private final HoldUseCases holds;
    private final FaultInjector faults;

    HoldController(HoldUseCases holds, FaultInjector faults) {
        this.holds = holds;
        this.faults = faults;
    }

    @PutMapping("/{holdKey}")
    @Operation(summary = "Place a hold (idempotent)",
            description = "201 = created now, 200 = replay of an earlier request with this key. Check `status`: HELD or REJECTED.")
    ResponseEntity<HoldResponse> placeHold(@PathVariable @Pattern(regexp = KEY_PATTERN) String holdKey,
                                           @Valid @RequestBody HoldRequest request) {
        faults.beforeOperation(request.supplierType());
        var result = holds.placeHold(new PlaceHoldCommand(holdKey, request.supplierId(), request.supplierType(),
                request.productCode(), request.serviceDate(), request.quantity()));
        faults.afterOperation(request.supplierType());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(HoldResponse.from(result.hold()));
    }

    @PostMapping("/{holdKey}/confirm")
    @Operation(summary = "Confirm a hold (idempotent)", description = "409 if the hold expired, was released or rejected.")
    HoldResponse confirm(@PathVariable @Pattern(regexp = KEY_PATTERN) String holdKey) {
        String type = holds.find(holdKey).map(Hold::supplierType).orElse(null);
        faults.beforeOperation(type);
        Hold hold = holds.confirm(holdKey);
        faults.afterOperation(type);
        return HoldResponse.from(hold);
    }

    @PostMapping("/{holdKey}/release")
    @Operation(summary = "Release a hold or confirmation (idempotent)",
            description = "Unknown keys get a RELEASED tombstone so a late hold request with that key reserves nothing.")
    HoldResponse release(@PathVariable @Pattern(regexp = KEY_PATTERN) String holdKey) {
        String type = holds.find(holdKey).map(Hold::supplierType).orElse(null);
        faults.beforeOperation(type);
        Hold hold = holds.release(holdKey);
        faults.afterOperation(type);
        return HoldResponse.from(hold);
    }

    @GetMapping("/{holdKey}")
    HoldResponse get(@PathVariable @Pattern(regexp = KEY_PATTERN) String holdKey) {
        return holds.find(holdKey).map(HoldResponse::from).orElseThrow(() -> new HoldNotFoundException(holdKey));
    }
}
