package dev.blackmarlin.core.http;

/** Continues to the next middleware, or to the route handler. */
@FunctionalInterface
public interface Next {
    void run() throws Exception;
}
