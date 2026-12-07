package com.tourledger.notification.adapter.in.web;

import com.tourledger.notification.application.port.in.ContactAdminUseCases;
import com.tourledger.notification.application.port.in.NotificationQueries;
import com.tourledger.notification.domain.model.Notification;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
class NotificationController {

    private final NotificationQueries queries;
    private final ContactAdminUseCases contacts;

    NotificationController(NotificationQueries queries, ContactAdminUseCases contacts) {
        this.queries = queries;
        this.contacts = contacts;
    }

    @GetMapping("/api/v1/notifications")
    @Operation(summary = "Notifications of one booking, oldest first")
    List<NotificationResponse> forBooking(@RequestParam UUID bookingId) {
        return queries.forBooking(bookingId).stream().map(NotificationResponse::from).toList();
    }

    @PutMapping("/api/v1/admin/contacts/{customerId}")
    @Operation(summary = "Create or fix a customer's contact details (typical fix before replaying a dead letter)")
    ResponseEntity<Void> upsertContact(@PathVariable String customerId, @Valid @RequestBody ContactRequest request) {
        contacts.upsertContact(customerId, request.email());
        return ResponseEntity.noContent().build();
    }

    record ContactRequest(@NotBlank @Email String email) {
    }

    record NotificationResponse(UUID id, UUID sourceEventId, UUID bookingId, String type, String recipient,
                                String subject, String status, int attempts, Instant createdAt, Instant sentAt) {

        static NotificationResponse from(Notification n) {
            return new NotificationResponse(n.id(), n.sourceEventId(), n.bookingId(), n.type().name(), n.recipient(),
                    n.subject(), n.status().name(), n.attempts(), n.createdAt(), n.sentAt());
        }
    }
}
