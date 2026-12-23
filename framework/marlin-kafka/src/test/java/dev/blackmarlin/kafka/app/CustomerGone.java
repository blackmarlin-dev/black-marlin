package dev.blackmarlin.kafka.app;

import dev.blackmarlin.annotations.NotRetryable;

/** The customer was deleted: no retry can bill them, so the event goes to the dead letters at once. */
@NotRetryable
public class CustomerGone extends RuntimeException {

    public CustomerGone(String customer) {
        super("customer " + customer + " was deleted");
    }
}
