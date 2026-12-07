package com.tourledger.booking.adapter.in.web;

import com.tourledger.booking.adapter.in.web.BookingDtos.SagaResponse;
import com.tourledger.booking.application.port.in.SagaAdminUseCases;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Operator endpoints (secured by the gateway in Phase 5). */
@RestController
@RequestMapping("/api/v1/admin/sagas")
@Tag(name = "Saga operations", description = "Sagas automation could not finish")
class SagaAdminController {

    private final SagaAdminUseCases admin;

    SagaAdminController(SagaAdminUseCases admin) {
        this.admin = admin;
    }

    @GetMapping("/needs-attention")
    @Operation(summary = "Sagas whose compensation kept failing, oldest first")
    List<SagaResponse> needingAttention(@RequestParam(defaultValue = "50") int limit) {
        return admin.needingAttention(limit).stream().map(SagaResponse::from).toList();
    }

    @PostMapping("/{sagaId}/retry-compensation")
    @Operation(summary = "Resume compensation after fixing the cause",
            description = "409 unless the saga is NEEDS_ATTENTION. Releases are idempotent, so retrying is always safe.")
    SagaResponse retry(@PathVariable UUID sagaId) {
        return SagaResponse.from(admin.retryCompensation(sagaId));
    }
}
