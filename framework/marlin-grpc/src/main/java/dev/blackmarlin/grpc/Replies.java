package dev.blackmarlin.grpc;

/**
 * Where a streaming rpc sends its replies. {@link #send} blocks while the client is slow to read,
 * so a handler can loop without filling memory. The stream ends when the method returns.
 *
 * @param <T> the reply message
 */
public interface Replies<T> {

    /**
     * Sends one reply.
     *
     * @throws GrpcException with {@code CANCELLED} when the client went away
     */
    void send(T reply);
}
