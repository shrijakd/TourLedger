package com.tourledger.tools.invariants;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Command line and environment.
 *
 * <pre>
 *   --run-id &lt;id&gt;       only bookings whose Idempotency-Key starts with "&lt;id&gt;-" (k6 RUN_ID); default: all
 *   --expect &lt;file&gt;     k6's expectations (accepted/unknown); default: &lt;results&gt;/&lt;run-id&gt;.expect if present
 *   --timeout 300s      how long liveness violations may take to clear (the system catching up)
 *   --interval 5s       time between snapshots
 * </pre>
 * Databases: {@code CHECKER_DB_HOST} (localhost), {@code CHECKER_DB_PORT} (5432), and per service
 * {@code CHECKER_<SERVICE>_USER/PASSWORD} (default: the service's own role, e.g. booking/booking).
 */
record CheckerOptions(String runId, Path expectFile, Duration timeout, Duration interval, Path resultsDir,
                      Map<String, String> env) {

    static CheckerOptions parse(String[] args, Map<String, String> env) {
        String runId = null;
        Path expect = null;
        Duration timeout = Duration.ofMinutes(5);
        Duration interval = Duration.ofSeconds(5);
        for (int i = 0; i < args.length; i++) {
            String value = i + 1 < args.length ? args[i + 1] : null;
            switch (args[i]) {
                case "--run-id" -> { runId = require(args[i], value); i++; }
                case "--expect" -> { expect = Path.of(require(args[i], value)); i++; }
                case "--timeout" -> { timeout = duration(require(args[i], value)); i++; }
                case "--interval" -> { interval = duration(require(args[i], value)); i++; }
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        Path results = Path.of(env.getOrDefault("CHECKER_RESULTS_DIR", "load-tests/results"));
        if (expect == null && runId != null && results.resolve(runId + ".expect").toFile().isFile()) {
            expect = results.resolve(runId + ".expect");
        }
        return new CheckerOptions(runId, expect, timeout, interval, results, env);
    }

    String jdbcUrl(String service) {
        return "jdbc:postgresql://%s:%s/%s_db".formatted(env.getOrDefault("CHECKER_DB_HOST", "localhost"),
                env.getOrDefault("CHECKER_DB_PORT", "5432"), service);
    }

    String user(String service) {
        return env.getOrDefault("CHECKER_" + service.toUpperCase() + "_USER", service);
    }

    String password(String service) {
        return env.getOrDefault("CHECKER_" + service.toUpperCase() + "_PASSWORD", service);
    }

    /** "300s", "5m", "1h" or an ISO-8601 duration. */
    static Duration duration(String text) {
        if (text.startsWith("P") || text.startsWith("p")) {
            return Duration.parse(text);
        }
        long n = Long.parseLong(text.substring(0, text.length() - 1));
        return switch (text.charAt(text.length() - 1)) {
            case 's' -> Duration.ofSeconds(n);
            case 'm' -> Duration.ofMinutes(n);
            case 'h' -> Duration.ofHours(n);
            default -> throw new IllegalArgumentException("not a duration: " + text);
        };
    }

    private static String require(String flag, String value) {
        if (value == null) {
            throw new IllegalArgumentException(flag + " needs a value");
        }
        return value;
    }
}
