package dev.blackmarlin.grpc;

/**
 * The messages a client streams to an rpc, read in a for loop. Each step blocks until the next
 * message arrives; the loop ends when the client finishes sending. It can be read once.
 *
 * @param <T> the request message
 */
public interface Requests<T> extends Iterable<T> {
}
