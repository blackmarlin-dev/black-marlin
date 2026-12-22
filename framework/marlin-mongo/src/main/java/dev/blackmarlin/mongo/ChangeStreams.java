package dev.blackmarlin.mongo;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The app's {@link OnChange} methods. Generated wiring adds them, one line per method:
 *
 * <pre>{@code
 * ChangeStreams.of(c).listen("orders", Order_Codec.INSTANCE, change -> audit.onOrder(change),
 *     "OrderAudit#onOrder", EnumSet.allOf(DocumentChange.Operation.class), 3);
 * }</pre>
 */
public final class ChangeStreams {

    /** Handles one change. */
    @FunctionalInterface
    public interface Handler<T> {
        void handle(DocumentChange<T> change) throws Exception;
    }

    /** One listener method. */
    public record Definition<T>(String collection, DocumentMapper<T> mapper, Handler<T> handler, String name,
                                Set<DocumentChange.Operation> operations, int attempts) {
    }

    private final List<Definition<?>> listeners = new ArrayList<>();

    private ChangeStreams() {
    }

    /** The app's listeners, created on first use. */
    public static ChangeStreams of(Container container) {
        synchronized (container) {
            return container.find(ChangeStreams.class).orElseGet(() -> {
                ChangeStreams streams = new ChangeStreams();
                container.register(ChangeStreams.class, streams);
                return streams;
            });
        }
    }

    public synchronized <T> void listen(String collection, DocumentMapper<T> mapper, Handler<T> handler, String name,
                                        Set<DocumentChange.Operation> operations, int attempts) {
        for (Definition<?> existing : listeners) {
            if (existing.name().equals(name)) {
                throw new IllegalStateException("Two @OnChange methods are named " + name + ". Give one another name with"
                    + " @OnChange(name = \"...\"): the name is what its position is saved under.");
            }
        }
        listeners.add(new Definition<>(collection, mapper, handler, name, Set.copyOf(operations), Math.max(1, attempts)));
    }

    public synchronized List<Definition<?>> list() {
        return List.copyOf(listeners);
    }
}
