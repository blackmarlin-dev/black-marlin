package dev.blackmarlin.core.config;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A config value that changes while the app runs. Declare it on a {@code @Config} record,
 * {@code Live<Integer> perMinute}, and read it with {@link #get()} each time you need it: a reload
 * that changes the key changes the value here, together with every other live value of that
 * reload. Components that aren't {@code Live} keep their startup value, and changing their key
 * reports that a restart is needed.
 *
 * @param <T> the value's type
 */
public final class Live<T> implements Supplier<T> {

    private volatile T value;
    private final List<Consumer<? super T>> listeners = new CopyOnWriteArrayList<>();

    private Live(T value) {
        this.value = value;
    }

    /**
     * A live value, for generated readers and for tests that build a record by hand.
     *
     * @param value the starting value
     * @param <T>   its type
     * @return the live value
     */
    public static <T> Live<T> of(T value) {
        return new Live<>(value);
    }

    /**
     * The current value.
     *
     * @return the value
     */
    @Override
    public T get() {
        return value;
    }

    /**
     * Runs {@code listener} with the new value after each reload that changes it, once every live
     * value of that reload has changed. A listener that throws is logged and doesn't stop the
     * others.
     *
     * @param listener what to run
     */
    public void onChange(Consumer<? super T> listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    void set(T next) {
        value = next;
    }

    List<Consumer<? super T>> listeners() {
        return listeners;
    }

    @Override
    public String toString() {
        return String.valueOf(value);
    }
}
