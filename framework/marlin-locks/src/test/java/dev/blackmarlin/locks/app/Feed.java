package dev.blackmarlin.locks.app;

import dev.blackmarlin.locks.Leader;
import java.util.concurrent.atomic.AtomicInteger;

public class Feed {

    public final AtomicInteger reads = new AtomicInteger();

    @Leader(value = "inventory:warehouse-feed", lease = "1s")
    public void read() throws InterruptedException {
        while (!Thread.currentThread().isInterrupted()) {
            reads.incrementAndGet();
            Thread.sleep(10);
        }
    }
}
