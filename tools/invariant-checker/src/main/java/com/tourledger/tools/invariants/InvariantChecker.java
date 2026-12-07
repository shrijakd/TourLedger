package com.tourledger.tools.invariants;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tourledger.tools.invariants.Snapshot.Expectations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Audits the databases after a load or chaos run and exits 0 only if every invariant holds.
 *
 * <p>Takes a snapshot every {@code --interval} until there is no violation left or {@code --timeout} has passed. A
 * liveness violation (a booking still pending, the ledger behind) is expected right after a run or a recovery and
 * must clear; the time it took is the run's convergence time. Any violation still present at the end fails the
 * run; safety violations seen in any snapshot are reported even if they later disappear.
 *
 * <pre>
 *   docker compose run --rm invariant-checker --run-id r1abc --timeout 5m
 * </pre>
 */
public final class InvariantChecker {

    public static void main(String[] args) {
        try {
            System.exit(run(CheckerOptions.parse(args, System.getenv())));
        } catch (IllegalArgumentException e) {
            System.err.println("invariant-checker: " + e.getMessage());
            System.exit(2);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(2);
        }
    }

    static int run(CheckerOptions options) throws Exception {
        Optional<Expectations> expectations = readExpectations(options);
        SnapshotLoader loader = new SnapshotLoader(options);
        Instant started = Instant.now();
        Instant deadline = started.plus(options.timeout());
        Set<String> safetySeen = new LinkedHashSet<>();

        Snapshot snapshot;
        List<Violation> violations;
        while (true) {
            snapshot = loader.load(expectations);
            violations = Invariants.evaluate(snapshot);
            violations.stream().filter(v -> v.kind() == Violation.Kind.SAFETY)
                    .forEach(v -> safetySeen.add(v.invariant() + " " + v.subject() + ": " + v.detail()));
            if (violations.isEmpty() || Instant.now().isAfter(deadline)) {
                break;
            }
            System.out.printf("  %4ds  %d booking(s), waiting for: %s%n",
                    Duration.between(started, Instant.now()).toSeconds(), snapshot.bookings().size(), summary(violations));
            Thread.sleep(options.interval().toMillis());
        }

        Duration converged = Duration.between(started, snapshot.takenAt());
        RunStatistics stats = RunStatistics.of(snapshot.bookings());
        print(options, expectations, stats, violations, safetySeen, converged);
        write(options, expectations, stats, violations, safetySeen, converged);
        return violations.isEmpty() && safetySeen.isEmpty() ? 0 : 1;
    }

    private static Optional<Expectations> readExpectations(CheckerOptions options) throws IOException {
        if (options.expectFile() == null) {
            return Optional.empty();
        }
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(options.expectFile())) {
            p.load(in);
        }
        return Optional.of(new Expectations(p.getProperty("run_id", options.runId()),
                Long.parseLong(p.getProperty("accepted", "0")), Long.parseLong(p.getProperty("unknown", "0")),
                Long.parseLong(p.getProperty("rejected", "0"))));
    }

    private static String summary(List<Violation> violations) {
        return violations.stream().collect(Collectors.groupingBy(Violation::invariant, LinkedHashMap::new,
                Collectors.counting())).toString();
    }

    private static void print(CheckerOptions options, Optional<Expectations> expectations, RunStatistics stats,
                              List<Violation> violations, Set<String> safetySeen, Duration converged) {
        System.out.println();
        System.out.println("Run " + (options.runId() == null ? "(all bookings)" : options.runId()));
        expectations.ifPresent(e -> System.out.printf("  client: %d accepted, %d unknown, %d rejected%n",
                e.accepted(), e.unknown(), e.rejected()));
        System.out.printf("  databases: %d bookings %s, failure reasons %s%n", stats.bookings(), stats.byStatus(),
                stats.failureReasons());
        System.out.printf("  accept rate over the run: %.1f bookings/s; saga completion (ms) %s%n",
                stats.acceptedPerSecond(), stats.completionMillis());
        System.out.println();
        Map<String, Long> byInvariant = violations.stream()
                .collect(Collectors.groupingBy(Violation::invariant, Collectors.counting()));
        for (String name : Invariants.ALL) {
            long n = byInvariant.getOrDefault(name, 0L);
            System.out.printf("  %-4s %-30s %s%n", n == 0 ? "OK" : "FAIL", name, n == 0 ? "" : n + " violation(s)");
        }
        violations.stream().limit(20).forEach(v -> System.out.printf("    %s %s %s: %s%n", v.kind(), v.invariant(),
                v.subject(), v.detail()));
        if (!safetySeen.isEmpty()) {
            System.out.println("  safety violations seen during the wait:");
            safetySeen.stream().limit(20).forEach(s -> System.out.println("    " + s));
        }
        System.out.println();
        System.out.println(violations.isEmpty() && safetySeen.isEmpty()
                ? "PASS: every invariant holds (converged after %ds)".formatted(converged.toSeconds())
                : "FAIL: %d violation(s) after %ds".formatted(violations.size(), converged.toSeconds()));
    }

    private static void write(CheckerOptions options, Optional<Expectations> expectations, RunStatistics stats,
                              List<Violation> violations, Set<String> safetySeen, Duration converged) throws IOException {
        Path dir = options.resultsDir();
        if (!Files.isDirectory(dir)) {
            return;
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("runId", options.runId());
        report.put("checkedAt", Instant.now());
        report.put("passed", violations.isEmpty() && safetySeen.isEmpty());
        report.put("convergedAfterSeconds", converged.toSeconds());
        report.put("expectations", expectations.orElse(null));
        report.put("statistics", stats);
        report.put("violations", violations.stream().limit(1000).toList());
        report.put("safetyViolationsSeen", new ArrayList<>(safetySeen));
        ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).enable(SerializationFeature.INDENT_OUTPUT);
        String name = (options.runId() == null ? "all" : options.runId()) + ".invariants.json";
        json.writeValue(dir.resolve(name).toFile(), report);
    }

    private InvariantChecker() {
    }
}
