package dev.blackmarlin.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * The live values a reload changes. Generated readers add to it in {@code update}; the reloader
 * applies them all, then runs their listeners, so code never sees half of a change.
 */
public final class LiveChanges {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.config");

    private record Pending<T>(Live<T> target, T value) {
        void set() {
            target.set(value);
        }

        void notifyListeners() {
            for (Consumer<? super T> listener : target.listeners()) {
                try {
                    listener.accept(value);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "A Live listener failed after a config reload: " + e, e);
                }
            }
        }
    }

    private final List<Pending<?>> pending = new ArrayList<>();

    /**
     * Queues {@code value} for {@code target} when it differs from the current value.
     *
     * @param target the live value in the running record
     * @param value  the value the reload read
     * @param <T>    the type
     */
    public <T> void set(Live<T> target, T value) {
        if (!Objects.equals(target.get(), value)) {
            pending.add(new Pending<>(target, value));
        }
    }

    /**
     * How many live values change.
     *
     * @return the count
     */
    public int size() {
        return pending.size();
    }

    void apply() {
        pending.forEach(Pending::set);
        pending.forEach(Pending::notifyListeners);
    }
}
