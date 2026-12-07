package com.tourledger.payment.application.service;

import java.util.UUID;

/** Published inside the command transaction; acted upon only if that transaction commits. */
record PspWorkAccepted(Kind kind, UUID id) {

    enum Kind { PAYMENT, REFUND }
}
