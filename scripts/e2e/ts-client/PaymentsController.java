package com.example.tsshop.orders.controller;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Header;
import dev.blackmarlin.annotations.Idempotent;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.validation.Max;
import dev.blackmarlin.validation.Min;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.NotEmpty;
import dev.blackmarlin.validation.Positive;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Public
@Controller("/payments")
public class PaymentsController {

    public enum Method { CARD, TRANSFER }

    public record Line(@NotBlank String sku, @Positive int quantity) {
    }

    public record PayRequest(Method method, @NotEmpty List<Line> lines) {
    }

    public record Payment(String id, Method method, int lines, String tenant, int attempt) {
    }

    private final Map<String, Payment> payments = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();

    @Post
    @Idempotent
    public Payment pay(@Body PayRequest request, @Header("X-Tenant") String tenant) {
        Payment p = new Payment(UUID.randomUUID().toString(), request.method(), request.lines().size(), tenant, calls.incrementAndGet());
        payments.put(p.id(), p);
        return p;
    }

    @dev.blackmarlin.annotations.Delete("/{id}")
    @dev.blackmarlin.annotations.Status(204)
    public void cancel(@Param String id) {
        payments.remove(id);
    }

    @Get("/{id}")
    public Optional<Payment> find(@Param String id) {
        return Optional.ofNullable(payments.get(id));
    }

    @Get
    public List<Payment> list(@Query @Min(1) @Max(50) Integer limit, @Query Method method) {
        return payments.values().stream().filter(p -> method == null || p.method() == method)
            .limit(limit == null ? 50 : limit).toList();
    }
}
