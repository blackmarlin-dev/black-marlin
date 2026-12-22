package dev.blackmarlin.grpc.errors;

import dev.blackmarlin.annotations.ErrorStatus;

@ErrorStatus(value = 404, title = "Order not found")
public class OrderNotFound extends RuntimeException {

    public OrderNotFound(String id) {
        super("No order " + id + ".");
    }
}
