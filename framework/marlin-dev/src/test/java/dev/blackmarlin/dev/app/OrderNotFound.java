package dev.blackmarlin.dev.app;

import dev.blackmarlin.annotations.ErrorStatus;

@ErrorStatus(value = 404, title = "Order not found")
public class OrderNotFound extends RuntimeException {
}
