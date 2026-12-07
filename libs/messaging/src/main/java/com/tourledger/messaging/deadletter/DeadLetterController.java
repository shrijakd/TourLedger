package com.tourledger.messaging.deadletter;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Operator API for dead letters (secured by the gateway in Phase 5). Same API in every consuming service. */
@RestController
@RequestMapping("/api/v1/admin/dead-letters")
public class DeadLetterController {

    private final DeadLetterStore store;
    private final DeadLetterReplayer replayer;

    public DeadLetterController(DeadLetterStore store, DeadLetterReplayer replayer) {
        this.store = store;
        this.replayer = replayer;
    }

    @GetMapping
    public List<DeadLetterView> list(@RequestParam(defaultValue = "PARKED") DeadLetterStatus status,
                                     @RequestParam(defaultValue = "100") int limit) {
        return store.list(status, Math.clamp(limit, 1, 1000)).stream().map(DeadLetterView::from).toList();
    }

    @GetMapping("/{id}")
    public DeadLetterView get(@PathVariable UUID id) {
        return store.find(id).map(DeadLetterView::from).orElseThrow(() -> new DeadLetterNotFoundException(id));
    }

    /** Re-publish to the source topic, after the cause was fixed. */
    @PostMapping("/{id}/replay")
    public DeadLetterView replay(@PathVariable UUID id) {
        return DeadLetterView.from(replayer.replay(id));
    }

    /** Decide a message must never be processed. Kept for audit, never deleted. */
    @PostMapping("/{id}/discard")
    public DeadLetterView discard(@PathVariable UUID id, @RequestBody DiscardRequest request) {
        return DeadLetterView.from(replayer.discard(id, request.note()));
    }

    public record DiscardRequest(String note) {
    }

    /** The payload is binary (Avro) and not shown; replay sends it unchanged. */
    public record DeadLetterView(UUID id, String consumer, String sourceTopic, String dltTopic, int dltPartition,
                                 long dltOffset, String messageKey, String eventId, String eventType,
                                 String errorClass, String errorMessage, DeadLetterStatus status, Instant failedAt,
                                 Instant replayedAt, int replayCount, UUID replayOf, String note,
                                 int payloadBytes) {

        static DeadLetterView from(DeadLetter d) {
            return new DeadLetterView(d.id(), d.consumer(), d.sourceTopic(), d.dltTopic(), d.dltPartition(),
                    d.dltOffset(), d.messageKey(), d.eventId(), d.eventType(), d.errorClass(), d.errorMessage(),
                    d.status(), d.failedAt(), d.replayedAt(), d.replayCount(), d.replayOf(), d.note(),
                    d.payload() == null ? 0 : d.payload().length);
        }
    }
}
