package dev.blackmarlin.core.spi;

/**
 * A protocol a feature serves beside HTTP, such as gRPC (ADR 0037), handed to the engine when the
 * app starts. An engine serves the protocols it recognises and refuses to start with any other,
 * naming {@link #needs()}.
 */
public interface Protocol {

    /** The protocol's name for messages, such as {@code gRPC}. */
    String name();

    /** What an engine that can't serve it should tell the developer, such as which engine to use. */
    String needs();
}
