package com.tourledger.booking.application.port.out;

import com.tourledger.booking.domain.model.BookingLine;
import com.tourledger.booking.domain.model.SupplierType;

import java.time.LocalDate;

/**
 * Driven port to the suppliers. The outcome types encode the single most important rule of the saga:
 * <b>an error is not a "no"</b>. Only a definitive answer from the supplier is {@code Rejected}/{@code Refused};
 * timeouts, 5xx, open circuit breakers and full bulkheads are all {@code Unknown}, and are retried with the same key.
 */
public interface SupplierGateway {

    /** Idempotent: the same {@code holdKey} always refers to the same hold at the supplier. */
    HoldOutcome hold(String holdKey, HoldRequest request);

    ConfirmOutcome confirm(String holdKey, SupplierType supplierType);

    /**
     * Compensation. Idempotent and safe for ANY state: releasing a hold the supplier never saw leaves a tombstone
     * there, so a hold request still in flight cannot reserve anything afterwards.
     */
    ReleaseOutcome release(String holdKey, SupplierType supplierType);

    record HoldRequest(SupplierType supplierType, String supplierId, String productCode, LocalDate serviceDate,
                       int quantity) {

        public static HoldRequest of(BookingLine line) {
            return new HoldRequest(line.supplierType(), line.supplierId(), line.productCode(), line.serviceDate(),
                    line.quantity());
        }
    }

    sealed interface HoldOutcome {
        record Held(String holdReference) implements HoldOutcome {
        }

        record Rejected(String reason) implements HoldOutcome {
        }

        record Unknown(String cause) implements HoldOutcome {
        }
    }

    sealed interface ConfirmOutcome {
        record Confirmed(String supplierReference) implements ConfirmOutcome {
        }

        /** The supplier will never confirm this hold (expired, released...). Requires compensation. */
        record Refused(String reason) implements ConfirmOutcome {
        }

        record Unknown(String cause) implements ConfirmOutcome {
        }
    }

    /** There is no "refused" for a release: any definitive answer means the supplier holds nothing for us. */
    sealed interface ReleaseOutcome {
        record Released(String finalStatus) implements ReleaseOutcome {
        }

        record Unknown(String cause) implements ReleaseOutcome {
        }
    }
}
