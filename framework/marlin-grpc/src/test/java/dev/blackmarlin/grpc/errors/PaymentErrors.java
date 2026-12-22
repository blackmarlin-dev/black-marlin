package dev.blackmarlin.grpc.errors;

import dev.blackmarlin.core.errors.ErrorAnswer;
import dev.blackmarlin.core.errors.ErrorMapper;

public class PaymentErrors implements ErrorMapper<PaymentDeclined> {

    @Override
    public ErrorAnswer map(PaymentDeclined e) {
        return ErrorAnswer.status(402).type("https://acme.dev/errors/declined").title("Payment declined")
            .with("retryAfter", e.retryAfter);
    }
}
