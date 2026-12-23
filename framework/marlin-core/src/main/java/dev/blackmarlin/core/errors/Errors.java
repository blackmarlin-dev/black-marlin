package dev.blackmarlin.core.errors;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the app's exceptions mean (ADR 0051): the {@code @ErrorStatus} classes and the
 * {@link ErrorMapper}s, which routes and rpcs consult before their own defaults, and the
 * {@code @NotRetryable} classes, which consumers and workers don't try again. For an answer, the
 * nearest class up the exception's hierarchy that has a status or mapper wins; for one class, its
 * mapper wins over its status.
 */
public final class Errors {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.errors");

    private record Status(int status, String type, String title) {
    }

    private record Mapper(ErrorMapper<?> mapper) {
    }

    private final Map<Class<?>, Status> statuses = new ConcurrentHashMap<>();
    private final java.util.Set<Class<?>> notRetryable = ConcurrentHashMap.newKeySet();
    private final Map<Class<?>, Mapper> mappers = new ConcurrentHashMap<>();
    /** The class each thrown class answers as, or this map itself for none. */
    private final Map<Class<?>, Object> resolved = new ConcurrentHashMap<>();

    /**
     * Registers an {@code @ErrorStatus} class; generated code calls this.
     *
     * @param type   the exception class
     * @param status the status, from 400 to 599
     * @param uri    the problem's type, or empty for {@code about:blank}
     * @param title  the title, or empty for the status's reason
     */
    public void status(Class<? extends Throwable> type, int status, String uri, String title) {
        ErrorAnswer.status(status);
        statuses.put(type, new Status(status, uri.isEmpty() ? null : uri, title.isEmpty() ? null : title));
        resolved.clear();
    }

    /**
     * Registers a class that consumers and workers don't retry ({@code @NotRetryable}, or
     * {@code @ErrorStatus(retry = false)}); generated code and features call this.
     *
     * @param type the exception class; its subclasses aren't retried either
     */
    public void notRetryable(Class<? extends Throwable> type) {
        notRetryable.add(type);
    }

    /**
     * Whether a consumer or worker that threw {@code error} should try again: false when its class
     * or a superclass is registered as not retryable.
     *
     * @param error what the consumer or worker threw
     * @return whether to use the remaining attempts
     */
    public boolean retryable(Throwable error) {
        if (notRetryable.isEmpty()) {
            return true;
        }
        for (Class<?> c = error.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if (notRetryable.contains(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Registers a mapper; generated wiring calls this for each {@link ErrorMapper} provider.
     *
     * @param type   the exception class it answers for
     * @param mapper the mapper
     * @param <E>    the exception
     * @throws IllegalStateException when another mapper already answers for {@code type}
     */
    public <E extends Throwable> void mapper(Class<E> type, ErrorMapper<E> mapper) {
        Mapper existing = mappers.putIfAbsent(type, new Mapper(mapper));
        if (existing != null && existing.mapper().getClass() != mapper.getClass()) {
            throw new IllegalStateException(existing.mapper().getClass().getName() + " and " + mapper.getClass().getName()
                + " both answer for " + type.getName() + ". Keep one of them, or make one map a subclass.");
        }
        resolved.clear();
    }

    /**
     * The answer for an exception, if it or a superclass has a mapper or {@code @ErrorStatus}.
     * A mapper that throws or returns null is logged and skipped, so the defaults answer.
     *
     * @param error the exception
     * @return the answer, with the exception's message as the detail when the answer has none
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Optional<ErrorAnswer> answer(Throwable error) {
        if (statuses.isEmpty() && mappers.isEmpty()) {
            return Optional.empty();
        }
        Object found = resolved.computeIfAbsent(error.getClass(), this::nearest);
        ErrorAnswer answer;
        if (found instanceof Mapper(ErrorMapper mapper)) {
            try {
                answer = mapper.map(error);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, mapper.getClass().getName() + " failed to map " + error.getClass().getName()
                    + "; answering with the defaults", e);
                return Optional.empty();
            }
            if (answer == null) {
                LOG.log(System.Logger.Level.ERROR, mapper.getClass().getName() + " returned null for " + error.getClass().getName()
                    + "; answering with the defaults. Return an ErrorAnswer, such as ErrorAnswer.status(400).");
                return Optional.empty();
            }
        } else if (found instanceof Status(int status, String uri, String title)) {
            answer = ErrorAnswer.status(status);
            answer = uri == null ? answer : answer.type(uri);
            answer = title == null ? answer : answer.title(title);
        } else {
            return Optional.empty();
        }
        return Optional.of(answer.detail() != null || error.getMessage() == null ? answer : answer.detail(error.getMessage()));
    }

    /** The mapper or status of the nearest class up {@code type}'s hierarchy, or this for none. */
    private Object nearest(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            Mapper mapper = mappers.get(c);
            if (mapper != null) {
                return mapper;
            }
            Status status = statuses.get(c);
            if (status != null) {
                return status;
            }
        }
        return this;
    }
}
