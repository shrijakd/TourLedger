package com.tourledger.notification.adapter.out.email;

import com.tourledger.notification.domain.model.Notification;

/**
 * Plain-text layout around the notification body. Plain text on purpose: it renders everywhere, cannot hide content
 * from screen readers, and has no HTML injection surface for values that come from other services.
 */
final class EmailTemplate {

    private EmailTemplate() {
    }

    static String plainText(Notification n) {
        String reference = n.bookingId().toString().substring(0, 8).toUpperCase();
        return """
                Hello,

                %s

                Booking reference: %s

                Kind regards,
                TourLedger

                --
                This is an automated message about booking %s. Please quote the booking reference if you contact us.
                """.formatted(n.body(), reference, n.bookingId());
    }
}
