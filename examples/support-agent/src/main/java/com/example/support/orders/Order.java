package com.example.support.orders;

import java.util.UUID;

public record Order(UUID id, String customer, OrderStatus status, String carrier) {
}
