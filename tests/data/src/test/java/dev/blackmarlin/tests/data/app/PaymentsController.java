package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Status;

@Authenticated
@Controller("/payments")
public class PaymentsController {

    private final Payments payments;

    public PaymentsController(Payments payments) {
        this.payments = payments;
    }

    @Post
    @Status(201)
    public Payment create(@Body Payment payment) {
        return payments.insert(payment);
    }
}
