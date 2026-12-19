package dev.blackmarlin.kafka.app;

import dev.blackmarlin.kafka.Event;
import dev.blackmarlin.kafka.Key;

/** Two records on one topic. */
@Event("test.shipments")
public sealed interface Shipment permits Shipment.Sent, Shipment.Delivered {

    record Sent(@Key String parcel, String carrier) implements Shipment {
    }

    record Delivered(@Key String parcel) implements Shipment {
    }
}
