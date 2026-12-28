package dev.blackmarlin.events.app;

import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.events.OnEvent;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/** Listens to the orders module's events and writes down what ran, in order. */
public class Listeners {

    public final List<String> ran = new CopyOnWriteArrayList<>();
    public final CountDownLatch asyncRan = new CountDownLatch(1);
    public volatile String asyncThread;
    public volatile String asyncTrace;
    private final AppEvents events;

    public Listeners(AppEvents events) {
        this.events = events;
    }

    @OnEvent(order = 1)
    public void second(OrderEvent.Placed event) {
        ran.add("second " + event.id());
    }

    @OnEvent(order = -1)
    public void first(OrderEvent.Placed event) {
        ran.add("first " + event.id());
    }

    @OnEvent
    public void family(OrderEvent event) {
        ran.add("family " + event.getClass().getSimpleName());
    }

    @OnEvent(when = OnEvent.When.AFTER_COMMIT)
    public void mail(OrderEvent.Placed event) {
        ran.add("mail " + event.id());
    }

    @OnEvent(async = true)
    public void stats(OrderEvent.Placed event) {
        asyncThread = Thread.currentThread().isVirtual() ? "virtual" : "platform";
        asyncTrace = TraceContext.current().map(TraceContext::traceId).orElse(null);
        asyncRan.countDown();
        throw new IllegalStateException("stats are down");
    }

    @OnEvent
    public void refund(OrderEvent.Cancelled event) throws IOException {
        switch (event.reason()) {
            case "unchecked" -> throw new IllegalArgumentException("no refund for " + event.id());
            case "checked" -> throw new IOException("the bank is unreachable");
            default -> ran.add("refund " + event.id());
        }
    }

    @OnEvent
    public void pong(Ping ping) {
        events.emit(new Ping(ping.n() + 1));
    }
}
