// TourLedger booking load test. One script, three scenarios (SCENARIO=...):
//
//   accept  ramp to RATE bookings/s (default 1000) and hold it: accept throughput and accept latency.
//           Pass: p99 of POST /bookings → 202 < 150 ms, < 1% errors.
//   saga    RATE bookings/s (default 50) with suppliers at 50–200 ms; a share of the bookings (POLL_SHARE) is
//           polled until CONFIRMED/FAILED: the customer's view of the whole saga. Pass: p99 < 2 s.
//   steady  RATE bookings/s (default 100) for DURATION, POST only: background traffic for the chaos experiments.
//
// Open model (arrival-rate executors): new bookings keep arriving at the target rate even when the system slows
// down, as real customers do. A closed model (N VUs in a loop) would slow its own arrivals and hide the queueing.
//
// Every booking carries Idempotency-Key "<RUN_ID>-<n>", which scopes the run for the invariant checker:
//   docker compose run --rm invariant-checker --run-id <RUN_ID>
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { textSummary } from 'https://jslib.k6.io/k6-summary/0.1.0/index.js';
import { bookingBody, createLoadTour, getBooking, requestBooking, setSupplierLatency } from './lib/tourledger.js';

const SCENARIO = __ENV.SCENARIO || 'accept';
const RUN_ID = __ENV.RUN_ID || `r${Date.now().toString(36)}`;
const CUSTOMER = __ENV.CUSTOMER_ID || 'agency-42';          // has an e-mail contact, so notifications are sent
const POLL_SHARE = Number(__ENV.POLL_SHARE || 0.2);
const POLL_EVERY_S = Number(__ENV.POLL_EVERY_MS || 100) / 1000;
const AWAIT_TIMEOUT_S = 60;
// Chaos runs raise it (10 ≈ 30 s of backoff) so clients ride out a crash instead of giving up: an "unknown" booking
// weakens the checker's RPO assertion from exact to a range.
const MAX_ATTEMPTS = Number(__ENV.MAX_ATTEMPTS || 5);

const accepted = new Counter('bookings_accepted');
const replayed = new Counter('bookings_replayed');          // accepted on a retry: the server had it already
const rejected = new Counter('bookings_rejected');          // 4xx: a bug in the test or the service
const unknown = new Counter('bookings_unknown');            // every attempt failed; may or may not exist
const timeToFinal = new Trend('booking_time_to_final', true);
const finals = new Counter('bookings_final');

const SCENARIOS = {
    accept: {
        executor: 'ramping-arrival-rate',
        exec: 'book',
        startRate: Math.ceil(Number(__ENV.RATE || 1000) / 10),
        timeUnit: '1s',
        stages: [
            { target: Number(__ENV.RATE || 1000), duration: __ENV.RAMP || '30s' },
            { target: Number(__ENV.RATE || 1000), duration: __ENV.DURATION || '60s' },
        ],
        preAllocatedVUs: 100,
        maxVUs: Number(__ENV.MAX_VUS || 400),
    },
    saga: {
        executor: 'constant-arrival-rate',
        exec: 'bookAndAwait',
        rate: Number(__ENV.RATE || 50),
        timeUnit: '1s',
        duration: __ENV.DURATION || '3m',
        preAllocatedVUs: 100,
        maxVUs: Number(__ENV.MAX_VUS || 400),
    },
    steady: {
        executor: 'constant-arrival-rate',
        exec: 'book',
        rate: Number(__ENV.RATE || 100),
        timeUnit: '1s',
        duration: __ENV.DURATION || '5m',
        preAllocatedVUs: 50,
        maxVUs: Number(__ENV.MAX_VUS || 300),
    },
};

const THRESHOLDS = {
    accept: {
        'http_req_duration{name:create_booking,attempt:first}': ['p(99)<150'],
        'http_req_failed{name:create_booking}': ['rate<0.01'],
        bookings_rejected: ['count<1'],
    },
    saga: {
        'booking_time_to_final{outcome:CONFIRMED}': ['p(99)<2000'],
        'bookings_final{outcome:TIMEOUT}': ['count<1'],
        bookings_rejected: ['count<1'],
    },
    steady: {
        bookings_rejected: ['count<1'],              // under chaos errors are expected and retried; 4xx never
    },
};

if (!SCENARIOS[SCENARIO]) {
    throw new Error(`unknown SCENARIO ${SCENARIO}; use accept, saga or steady`);
}

export const options = {
    scenarios: { [SCENARIO]: SCENARIOS[SCENARIO] },
    thresholds: THRESHOLDS[SCENARIO],
    summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
    discardResponseBodies: false,
    setupTimeout: '30s',
};

export function setup() {
    const latency = __ENV.SUPPLIER_LATENCY || (SCENARIO === 'saga' ? '50-200' : '');
    if (latency) {
        setSupplierLatency(latency);
    }
    return createLoadTour(RUN_ID);
}

function submit(tour) {
    const key = `${RUN_ID}-${exec.scenario.iterationInTest}`;
    const result = requestBooking(bookingBody(tour, CUSTOMER), key, MAX_ATTEMPTS);
    if (result.outcome === 'accepted') {
        accepted.add(1);
        if (result.replayed) {
            replayed.add(1);
        }
    } else if (result.outcome === 'rejected') {
        rejected.add(1, { status: String(result.status) });
    } else {
        unknown.add(1);
    }
    check(result, { 'booking accepted': (r) => r.outcome === 'accepted' });
    return result;
}

export function book(tour) {
    submit(tour);
}

/** POST, then (for a sample) poll like a customer until the booking is CONFIRMED or FAILED. */
export function bookAndAwait(tour) {
    const started = Date.now();
    const result = submit(tour);
    if (result.outcome !== 'accepted' || Math.random() >= POLL_SHARE) {
        return;
    }
    while ((Date.now() - started) / 1000 < AWAIT_TIMEOUT_S) {
        sleep(POLL_EVERY_S);
        const res = getBooking(result.id);
        const status = res.status === 200 ? res.json('status') : null;
        if (status === 'CONFIRMED' || status === 'FAILED') {
            timeToFinal.add(Date.now() - started, { outcome: status });
            finals.add(1, { outcome: status });
            return;
        }
    }
    finals.add(1, { outcome: 'TIMEOUT' });
}

export function handleSummary(data) {
    const dir = __ENV.RESULTS_DIR || 'results';
    const count = (name) => (data.metrics[name] ? data.metrics[name].values.count : 0);
    // What the client was told; the invariant checker compares it with what the databases contain.
    const expectations = [
        `run_id=${RUN_ID}`,
        `scenario=${SCENARIO}`,
        `accepted=${count('bookings_accepted')}`,
        `unknown=${count('bookings_unknown')}`,
        `rejected=${count('bookings_rejected')}`,
        '',
    ].join('\n');
    return {
        stdout: textSummary(data, { indent: ' ', enableColors: false }),
        [`${dir}/${RUN_ID}-${SCENARIO}.summary.json`]: JSON.stringify(data, null, 1),
        [`${dir}/${RUN_ID}.expect`]: expectations,
    };
}
