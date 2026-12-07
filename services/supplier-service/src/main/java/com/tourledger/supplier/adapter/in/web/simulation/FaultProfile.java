package com.tourledger.supplier.adapter.in.web.simulation;

/**
 * How badly one supplier type behaves.
 *
 * @param minLatencyMs     lower bound of the artificial latency added to every call
 * @param maxLatencyMs     upper bound (uniformly distributed)
 * @param errorRate        probability [0..1] of failing BEFORE doing anything (clean 503: nothing happened)
 * @param timeoutRate      probability of a very slow response: the work IS done, but after the caller's timeout
 * @param lostResponseRate probability of doing the work, committing, and then failing the response
 *                         (the caller sees an error although the hold exists: the nastiest real-world case)
 */
public record FaultProfile(int minLatencyMs, int maxLatencyMs, double errorRate, double timeoutRate,
                           double lostResponseRate) {

    public FaultProfile {
        if (minLatencyMs < 0 || maxLatencyMs < minLatencyMs) {
            throw new IllegalArgumentException("latency bounds must satisfy 0 <= min <= max");
        }
        requireProbability(errorRate, "errorRate");
        requireProbability(timeoutRate, "timeoutRate");
        requireProbability(lostResponseRate, "lostResponseRate");
    }

    public static FaultProfile healthy() {
        return new FaultProfile(0, 0, 0, 0, 0);
    }

    private static void requireProbability(double p, String name) {
        if (p < 0 || p > 1) {
            throw new IllegalArgumentException(name + " must be within [0, 1]");
        }
    }
}
