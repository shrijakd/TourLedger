package com.tourledger.messaging.deadletter;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DeadLetterHeadersTest {

    @Test
    void springRetryBookkeepingHeadersAreNotReplayed() {
        assertThat(DeadLetterRecorder.isBookkeeping("kafka_dlt-exception-fqcn")).isTrue();
        assertThat(DeadLetterRecorder.isBookkeeping("retry_topic-attempts")).isTrue();
        assertThat(DeadLetterRecorder.isBookkeeping("eventType")).isFalse();
        assertThat(DeadLetterRecorder.isBookkeeping("traceparent")).isFalse();
    }

    @Test
    void binaryHeaderValuesSurviveTheJsonRoundTrip() {
        Map<String, byte[]> headers = new LinkedHashMap<>();
        headers.put("eventType", "BookingConfirmed".getBytes(StandardCharsets.UTF_8));
        headers.put("binary", new byte[]{0, -1, 42, 127, -128});
        headers.put("empty", null);

        Map<String, byte[]> decoded = DeadLetterStore.decode(DeadLetterStore.encode(headers));

        assertThat(decoded).containsOnlyKeys("eventType", "binary", "empty");
        assertThat(decoded.get("binary")).containsExactly(0, -1, 42, 127, -128);
        assertThat(new String(decoded.get("eventType"), StandardCharsets.UTF_8)).isEqualTo("BookingConfirmed");
        assertThat(decoded.get("empty")).isNull();
    }
}
