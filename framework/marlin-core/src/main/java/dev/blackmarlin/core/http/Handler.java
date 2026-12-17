package dev.blackmarlin.core.http;

/** Handles one request. Throw {@link HttpStatusException} to send an error status. */
@FunctionalInterface
public interface Handler {
    void handle(Context ctx) throws Exception;
}
