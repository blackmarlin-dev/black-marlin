package dev.blackmarlin.locks;

import dev.blackmarlin.core.inject.Container;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's {@link Leader} methods. Generated wiring adds them, one line per method:
 *
 * <pre>{@code
 * Leaders.of(c).leader("inventory:warehouse-feed", () -> feed.readWarehouseFeed(), "Feed#readWarehouseFeed", 30000);
 * }</pre>
 */
public final class Leaders {

    /** The leader's work. */
    @FunctionalInterface
    public interface Task {
        void run() throws Exception;
    }

    /** One leader method. */
    public record Definition(String name, Task task, String source, Duration lease) {
    }

    private final List<Definition> leaders = new ArrayList<>();

    private Leaders() {
    }

    /** The app's leaders, created on first use. */
    public static Leaders of(Container container) {
        synchronized (container) {
            return container.find(Leaders.class).orElseGet(() -> {
                Leaders leaders = new Leaders();
                container.register(Leaders.class, leaders);
                return leaders;
            });
        }
    }

    public synchronized void leader(String name, Task task, String source, long leaseMs) {
        for (Definition existing : leaders) {
            if (existing.name().equals(name)) {
                throw new IllegalStateException("Two @Leader methods use lock " + name + ": " + existing.source() + " and " + source
                    + ". Give one another name, so each has its own lock.");
            }
        }
        leaders.add(new Definition(name, task, source, Duration.ofMillis(leaseMs)));
    }

    public synchronized List<Definition> list() {
        return List.copyOf(leaders);
    }
}
