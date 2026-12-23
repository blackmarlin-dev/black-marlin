package dev.blackmarlin.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The relay's warnings read as one sentence, whatever the driver's message ends with. */
class RelayMessagesTest {

    @Test
    void aReasonLosesItsFullStopsSoTheSentenceGoesOn() {
        assertEquals("The connection attempt failed", Kafka.withoutFinalStop("The connection attempt failed.. "));
        assertEquals("Read timed out", Kafka.withoutFinalStop("Read timed out"));
        assertEquals("no details", Kafka.withoutFinalStop(null));
    }
}
