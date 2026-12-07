package com.tourledger.observability;

import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;

import java.util.concurrent.ExecutorService;

/**
 * Executors a service creates itself (rather than Spring's, which get
 * {@link org.springframework.core.task.support.ContextPropagatingTaskDecorator}) lose the caller's trace: the span is
 * a thread-local. Wrapping captures the submitting thread's context (current observation, span, MDC) and restores it
 * around the task, so work handed to another thread stays in the same trace.
 */
public final class TracingExecutors {

    private static final ContextSnapshotFactory SNAPSHOTS = ContextSnapshotFactory.builder().build();

    private TracingExecutors() {
    }

    public static ExecutorService propagating(ExecutorService delegate) {
        return ContextExecutorService.wrap(delegate, SNAPSHOTS);
    }
}
