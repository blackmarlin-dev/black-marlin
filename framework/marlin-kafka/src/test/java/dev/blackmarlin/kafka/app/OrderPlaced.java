package dev.blackmarlin.kafka.app;

import dev.blackmarlin.kafka.Event;
import dev.blackmarlin.kafka.Key;
import dev.blackmarlin.validation.NotBlank;
import java.util.UUID;

@Event("test.orders.placed")
public record OrderPlaced(@Key UUID orderId, @NotBlank String customer, long cents) {
}
