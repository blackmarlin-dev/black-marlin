package dev.blackmarlin.core.inject;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Holds application-scoped objects by type. Generated wiring fills it at startup; there is no
 * scanning or reflection. Module boundaries are checked at compile time, so at runtime one
 * container serves the whole app.
 */
public final class Container {

    private final Map<Class<?>, Object> instances = new LinkedHashMap<>();
    private final Map<Class<?>, Object> overrides = new LinkedHashMap<>();
    private final Set<Class<?>> usedOverrides = new HashSet<>();

    /**
     * Replaces a provider before the app is wired, for tests: wherever {@code type} is provided
     * or injected, {@code instance} is used instead and the real one isn't created. The type is
     * the class listed in a module's providers, or an interface a provider is injected as.
     *
     * @param type     the provided or injected type
     * @param instance what to use instead
     * @param <T>      the type
     */
    public synchronized <T> void override(Class<T> type, T instance) {
        if (instance == null) {
            throw new IllegalArgumentException("Cannot override " + type.getName() + " with null");
        }
        overrides.put(type, instance);
    }

    /**
     * Creates and registers a provider, unless a test overrode its type. Generated wiring calls
     * this for every provider and controller.
     *
     * @param type    the provider's type
     * @param factory creates it
     * @param <T>     the type
     * @return the registered instance
     */
    public <T> T provide(Class<T> type, Supplier<? extends T> factory) {
        T instance;
        synchronized (this) {
            instance = overridden(type);
        }
        if (instance == null) {
            instance = factory.get();
        }
        register(type, instance);
        return instance;
    }

    /**
     * What to inject where {@code type} is asked for and {@code value} was chosen as its one
     * provider: the override of {@code type} if a test set one, else {@code value}. Generated
     * wiring calls this when a dependency on an interface resolves to a provider.
     *
     * @param type  the type asked for
     * @param value the provider chosen for it
     * @param <T>   the type
     * @return the value to inject
     */
    public synchronized <T> T resolve(Class<T> type, T value) {
        T instance = overridden(type);
        return instance != null ? instance : value;
    }

    /**
     * Overrides that no provider or dependency used, usually a type no module provides.
     *
     * @return the unused overrides' types
     */
    public synchronized List<Class<?>> unusedOverrides() {
        return overrides.keySet().stream().filter(t -> !usedOverrides.contains(t)).toList();
    }

    private <T> T overridden(Class<T> type) {
        Object instance = overrides.get(type);
        if (instance == null) {
            return null;
        }
        usedOverrides.add(type);
        return type.cast(instance);
    }

    /**
     * The instance registered for {@code type}, created with {@code factory} the first time it's
     * asked for. A test's override wins. Generated wiring uses this for objects several modules
     * may ask for without any of them providing it, such as {@code @Config} records.
     *
     * @param type    the type
     * @param factory creates it the first time
     * @param <T>     the type
     * @return the shared instance
     */
    public synchronized <T> T shared(Class<T> type, Supplier<? extends T> factory) {
        Object existing = instances.get(type);
        if (existing != null) {
            return type.cast(existing);
        }
        T instance = overridden(type);
        if (instance == null) {
            instance = factory.get();
        }
        register(type, instance);
        return instance;
    }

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
