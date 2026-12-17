package dev.blackmarlin.core.http;

/** Turns an unhandled exception into a response. The default sends an RFC 9457 problem. */
@FunctionalInterface
public interface ErrorHandler {
    void handle(Throwable error, Context ctx) throws Exception;
}
