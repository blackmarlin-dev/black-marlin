package dev.blackmarlin.core.inject;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Holds application-scoped objects by type. Generated wiring fills it at startup; there is no
 * scanning or reflection. Module boundaries are checked at compile time, so at runtime one
 * container serves the whole app.
 */
public final class Container {

    private final Map<Class<?>, Object> instances = new LinkedHashMap<>();

    public synchronized <T> void register(Class<T> type, T instance) {
        if (instance == null) {
            throw new IllegalArgumentException("Cannot register null for " + type.getName());
        }
        Object existing = instances.putIfAbsent(type, instance);
        if (existing != null && existing != instance) {
            throw new IllegalStateException("Two providers for " + type.getName()
                + ". Each type is provided by one module; export it from there and import that module.");
        }
    }

    public synchronized <T> T get(Class<T> type) {
        Object instance = instances.get(type);
        if (instance == null) {
            throw new IllegalStateException("No provider for " + type.getName()
                + ". Add it to a module's providers, or export it from a module you import.");
        }
        return type.cast(instance);
    }

    public synchronized <T> Optional<T> find(Class<T> type) {
        return Optional.ofNullable(type.cast(instances.get(type)));
    }

    public synchronized boolean contains(Class<?> type) {
        return instances.containsKey(type);
    }

    /** Everything registered, in registration order. */
    public synchronized Map<Class<?>, Object> all() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(instances));
    }
}
