package dev.blackmarlin.queue.app;

import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.Queues;

public class Signups {

    private final Queue<Email> emails;

    public Signups(Queues queues) {
        this.emails = queues.of("emails", Email.class);
    }

    public String signUp(String address) {
        return emails.job(new Email(address)).id("welcome:" + address).add();
    }
}
