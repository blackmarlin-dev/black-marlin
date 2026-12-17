package dev.blackmarlin.core.spi;

/** What an engine calls for each request. Core provides the implementation. */
@FunctionalInterface
public interface RequestDispatcher {
    void dispatch(Exchange exchange);
}
