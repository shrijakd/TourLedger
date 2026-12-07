package com.tourledger.messaging.deadletter;

public enum DeadLetterStatus {
    /** Waiting for a fix and a replay (or a decision to discard). */
    PARKED,
    /** Re-published to its source topic. If it fails again it comes back as a NEW dead letter (replayOf = this id). */
    REPLAYED,
    /** An operator decided it must never be processed (e.g. a test event that leaked to production). */
    DISCARDED
}
