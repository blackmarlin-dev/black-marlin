package dev.blackmarlin.core.client;

import java.util.concurrent.Callable;

/**
 * The caller's device and network together (ADR 0059), for code that wants both, and a snapshot
 * of them for work that runs after the request, such as a queue job:
 *
 * <pre>{@code
 * queue.add("payments.review", new Review(paymentId, client.snapshot()));
 * // in the job
 * client.restore(review.client(), () -> reviewer.check(review.paymentId()));
 * }</pre>
 */
public final class ClientContext {

    /** The device and network as they were, as plain values that serialize as JSON. */
    public record Snapshot(Device device, Network network) {

        public Snapshot {
            device = device == null ? Device.NONE : device;
            network = network == null ? Network.NONE : network;
        }
    }

    private static final ScopedValue<Snapshot> RESTORED = ScopedValue.newInstance();

    private final DeviceContext device;
    private final NetworkContext network;

    public ClientContext(DeviceContext device, NetworkContext network) {
        this.device = device;
        this.network = network;
    }

    public DeviceContext device() {
        return device;
    }

    public NetworkContext network() {
        return network;
    }

    /** The device and network now, to carry into later work. */
    public Snapshot snapshot() {
        return new Snapshot(device.current(), network.current());
    }

    /**
     * Runs {@code work} with the contexts reporting {@code snapshot}, as in the request that made it.
     *
     * @throws Exception what the work throws
     */
    public <T> T restore(Snapshot snapshot, Callable<T> work) throws Exception {
        return ScopedValue.where(RESTORED, snapshot == null ? new Snapshot(null, null) : snapshot).call(work::call);
    }

    static Snapshot restored() {
        return RESTORED.isBound() ? RESTORED.get() : null;
    }
}
