package dev.blackmarlin.grpc.errors;

public class PaymentDeclined extends RuntimeException {

    public final int retryAfter;

    public PaymentDeclined(int retryAfter) {
        super("The card was declined.");
        this.retryAfter = retryAfter;
    }
}
