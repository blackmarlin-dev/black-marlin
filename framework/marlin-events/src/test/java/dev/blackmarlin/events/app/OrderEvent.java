package dev.blackmarlin.events.app;

/** The orders module's events, a sealed family one listener can take whole. */
public sealed interface OrderEvent permits OrderEvent.Placed, OrderEvent.Cancelled {

    record Placed(String id) implements OrderEvent {
    }

    record Cancelled(String id, String reason) implements OrderEvent {
    }
}
