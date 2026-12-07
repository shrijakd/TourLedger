// Shared helpers for the TourLedger k6 scripts: the load tour, a realistic booking body, and a client that retries
// like a well-behaved real client (same Idempotency-Key, jittered backoff).
import http from 'k6/http';
import { sleep } from 'k6';

export const urls = {
    booking: __ENV.BOOKING_URL || 'http://localhost:8101',
    supplier: __ENV.SUPPLIER_URL || 'http://localhost:8102',
    payment: __ENV.PAYMENT_URL || 'http://localhost:8103',
};

const JSON_HEADERS = { 'Content-Type': 'application/json' };

/**
 * A tour across all of 2027 with one Paris segment. Service dates are spread over the year, so the load is spread
 * over ~365 inventory rows per product instead of hammering one (the seeded demo tour lasts five days: its hotel
 * would be sold out after a few thousand bookings and every later booking would be compensated).
 */
export function createLoadTour(runId) {
    const res = http.post(`${urls.booking}/api/v1/tours`, JSON.stringify({
        code: `LOAD-${runId}`.slice(0, 40),
        name: `Load test ${runId}`,
        startDate: '2027-01-01',
        endDate: '2027-12-31',
        segments: [{ city: 'Paris', countryCode: 'FR', startDate: '2027-01-01', endDate: '2027-12-31' }],
    }), { headers: JSON_HEADERS, tags: { name: 'create_tour' } });
    if (res.status !== 201) {
        throw new Error(`cannot create the load tour: HTTP ${res.status} ${res.body}`);
    }
    const tour = res.json();
    return { tourId: tour.id, segmentId: tour.segments[0].id };
}

/** "50-200" → supplier-service answers every call after 50..200 ms (no errors). */
export function setSupplierLatency(range) {
    const [min, max] = range.split('-').map(Number);
    const res = http.put(`${urls.supplier}/api/v1/admin/simulation`, JSON.stringify({
        defaults: { minLatencyMs: min, maxLatencyMs: max, errorRate: 0, timeoutRate: 0, lostResponseRate: 0 },
    }), { headers: JSON_HEADERS, tags: { name: 'admin' } });
    if (res.status !== 200) {
        throw new Error(`cannot set the supplier simulation: HTTP ${res.status} ${res.body}`);
    }
}

function serviceDate() {
    const day = 1 + Math.floor(Math.random() * 364);                 // 2027-01-02 .. 2027-12-31
    return new Date(Date.UTC(2027, 0, 1 + day)).toISOString().slice(0, 10);
}

function line(segmentId, type, supplierId, productCode, date, quantity, cost, sell, freeDays, penaltyPct) {
    return {
        segmentId, supplierType: type, supplierId, productCode, serviceDate: date, quantity,
        unitCost: { amount: cost, currency: 'EUR' }, unitSellPrice: { amount: sell, currency: 'EUR' },
        cancellationPolicy: { freeCancellationWorkingDays: freeDays, penaltyPercentAfterDeadline: penaltyPct },
    };
}

/** Three suppliers per booking (hotel, museum, train): three parallel holds, three confirms, one charge. */
export function bookingBody(tour, customerId) {
    const date = serviceDate();
    return JSON.stringify({
        tourId: tour.tourId,
        customerId,
        paymentMethodToken: 'tok_visa',
        lines: [
            line(tour.segmentId, 'HOTEL', 'HTL-PAR-001', 'DBL-STD', date, 1, '100.00', '130.00', 3, 50),
            line(tour.segmentId, 'ENTRANCE', 'LOUVRE', 'ADULT', date, 2, '17.00', '22.00', 0, 100),
            line(tour.segmentId, 'TRAIN', 'TRN-EUROSTAR', 'PAR-BRU-2ND', date, 1, '80.00', '95.00', 2, 100),
        ],
    });
}

/**
 * POST /bookings like a careful client: on a timeout, a 5xx or a 429 it retries with the SAME Idempotency-Key, so a
 * request that was committed but whose answer was lost returns the same booking instead of creating a second one.
 *
 * @returns {{outcome: 'accepted'|'rejected'|'unknown', id?: string, replayed?: boolean, status?: number}}
 *          unknown = every attempt failed; the booking may or may not exist (the invariant checker accepts both).
 */
export function requestBooking(body, key, maxAttempts = 5) {
    let last;
    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
        last = http.post(`${urls.booking}/api/v1/bookings`, body, {
            headers: Object.assign({ 'Idempotency-Key': key }, JSON_HEADERS),
            tags: { name: 'create_booking', attempt: attempt === 1 ? 'first' : 'retry' },
            timeout: '10s',
        });
        if (last.status === 202) {
            return { outcome: 'accepted', id: last.json('bookingId'), replayed: last.headers['Idempotent-Replayed'] === 'true' };
        }
        const retryable = last.status === 0 || last.status === 408 || last.status === 429 || last.status >= 500;
        if (!retryable) {
            return { outcome: 'rejected', status: last.status };
        }
        sleep(Math.min(0.25 * 2 ** (attempt - 1), 4) * (0.5 + Math.random()));   // 0.25 s, 0.5 s, 1 s, 2 s (± jitter)
    }
    return { outcome: 'unknown', status: last.status };
}

export function getBooking(id) {
    return http.get(`${urls.booking}/api/v1/bookings/${id}`, { tags: { name: 'get_booking' }, timeout: '5s' });
}
