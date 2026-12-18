package dev.blackmarlin.queue.app;

import dev.blackmarlin.queue.QueueJob;
import dev.blackmarlin.queue.Worker;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class Mailer {

    public final List<String> sent = new CopyOnWriteArrayList<>();

    @Worker(value = "emails", concurrency = 2)
    public void send(Email email, QueueJob job) {
        if (email.to().startsWith("bounce")) {
            throw new IllegalStateException("The mailbox " + email.to() + " doesn't exist");
        }
        sent.add(email.to() + " #" + job.attempt());
    }
}
