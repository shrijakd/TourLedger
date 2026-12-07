package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.LineId;
import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.kernel.money.Money;

import java.time.LocalDate;

/**
 * One supplier service within a {@link Booking}. Entity inside the Booking aggregate: it has an identity, but it is
 * only ever modified through the aggregate root so the root can enforce cross-line invariants
 * ("no partial booking"). Hence every mutator is package-private.
 */
public final class BookingLine {

    private final LineId id;
    private final SegmentId segmentId;
    private final String supplierCountry;
    private final SupplierType supplierType;
    private final String supplierId;
    private final String productCode;
    private final LocalDate serviceDate;
    private final int quantity;
    private final Money unitCost;
    private final Money unitSellPrice;
    private final CancellationPolicy cancellationPolicy;

    private LineStatus status;
    private String holdReference;
    private String supplierReference;
    private String rejectionReason;

    BookingLine(LineId id, LineRequest request, String supplierCountry) {
        this.id = id;
        this.segmentId = request.segmentId();
        this.supplierCountry = supplierCountry;
        this.supplierType = request.supplierType();
        this.supplierId = request.supplierId();
        this.productCode = request.productCode();
        this.serviceDate = request.serviceDate();
        this.quantity = request.quantity();
        this.unitCost = request.unitCost();
        this.unitSellPrice = request.unitSellPrice();
        this.cancellationPolicy = request.cancellationPolicy();
        this.status = LineStatus.PENDING;
    }

    /** Rebuilds a line from storage. Only persistence adapters should call this. */
    public static BookingLine rehydrate(LineId id, LineRequest request, String supplierCountry, LineStatus status,
                                        String holdReference, String supplierReference, String rejectionReason) {
        BookingLine line = new BookingLine(id, request, supplierCountry);
        line.status = status;
        line.holdReference = holdReference;
        line.supplierReference = supplierReference;
        line.rejectionReason = rejectionReason;
        return line;
    }

    void markHoldRequested() {
        transitionTo(LineStatus.HOLD_REQUESTED);
    }

    void markHeld(String holdReference) {
        transitionTo(LineStatus.HELD);
        this.holdReference = holdReference;
    }

    void markRejected(String reason) {
        transitionTo(LineStatus.REJECTED);
        this.rejectionReason = reason;
    }

    void markConfirmed(String supplierReference) {
        transitionTo(LineStatus.CONFIRMED);
        this.supplierReference = supplierReference;
    }

    void markReleased() {
        transitionTo(LineStatus.RELEASED);
    }

    private void transitionTo(LineStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new IllegalStateTransitionException("line " + id.value(), status, target);
        }
        this.status = target;
    }

    public Money cost() {
        return unitCost.times(quantity);
    }

    public Money sellPrice() {
        return unitSellPrice.times(quantity);
    }

    public LineId id() {
        return id;
    }

    public SegmentId segmentId() {
        return segmentId;
    }

    public String supplierCountry() {
        return supplierCountry;
    }

    public SupplierType supplierType() {
        return supplierType;
    }

    public String supplierId() {
        return supplierId;
    }

    public String productCode() {
        return productCode;
    }

    public LocalDate serviceDate() {
        return serviceDate;
    }

    public int quantity() {
        return quantity;
    }

    public Money unitCost() {
        return unitCost;
    }

    public Money unitSellPrice() {
        return unitSellPrice;
    }

    public CancellationPolicy cancellationPolicy() {
        return cancellationPolicy;
    }

    public LineStatus status() {
        return status;
    }

    public String holdReference() {
        return holdReference;
    }

    public String supplierReference() {
        return supplierReference;
    }

    public String rejectionReason() {
        return rejectionReason;
    }
}
