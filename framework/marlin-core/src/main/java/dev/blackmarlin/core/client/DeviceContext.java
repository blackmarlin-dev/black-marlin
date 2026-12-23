package dev.blackmarlin.core.client;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.RequestScope;
import java.util.Optional;
import java.util.function.Function;

/**
 * The caller's device, for business logic (ADR 0059): inject it and ask during a request. One
 * instance serves every request, reading the one being served, so singletons can hold it.
 *
 * <pre>{@code
 * if (device.isNew() && amount.compareTo(LIMIT) > 0) {
 *     return hold(transfer, "a large transfer from a new device");
 * }
 * }</pre>
 *
 * Nothing is known outside a request, or without marlin-devices ({@code marlin add devices}):
 * {@link #current()} is {@link Device#NONE}, never null. Inside {@link ClientContext#restore}, it's
 * the snapshot's device.
 */
public final class DeviceContext {

    private static final String ATTRIBUTE = "marlin.client.device";

    private volatile Function<Context, Device> resolver;

    /** Where devices come from; marlin-devices connects itself as the app starts. */
    public void connect(Function<Context, Device> resolver) {
        this.resolver = resolver;
    }

    /** Whether something supplies devices, such as marlin-devices. */
    public boolean installed() {
        return resolver != null;
    }

    /** The device, looked up once per request. */
    public Device current() {
        ClientContext.Snapshot restored = ClientContext.restored();
        if (restored != null) {
            return restored.device();
        }
        Function<Context, Device> r = resolver;
        Optional<Context> found = RequestScope.find();
        if (r == null || found.isEmpty()) {
            return Device.NONE;
        }
        Context ctx = found.get();
        Device known = ctx.attribute(ATTRIBUTE);
        if (known == null) {
            Device resolved = r.apply(ctx);
            known = resolved == null ? Device.NONE : resolved;
            ctx.attribute(ATTRIBUTE, known);
        }
        return known;
    }

    /** Looks the device up again on the next call in this request, such as after sign-in linked it to the account. */
    public void forget() {
        RequestScope.find().ifPresent(ctx -> ctx.attribute(ATTRIBUTE, null));
    }

    public boolean known() {
        return current().known();
    }

    public Optional<String> id() {
        return Optional.ofNullable(current().id());
    }

    public Optional<String> name() {
        return Optional.ofNullable(current().name());
    }

    public Optional<String> platform() {
        return Optional.ofNullable(current().platform());
    }

    /**
     * The account first signed in on this device within {@code marlin.devices.new-for} (default a day),
     * including a new account's first device. Sign-in's new-device rules skip the first device.
     */
    public boolean isNew() {
        return current().isNew();
    }

    /** Trusted after a second factor, until {@code marlin.devices.trust-for} runs out. */
    public boolean isTrusted() {
        return current().trusted();
    }

    public boolean isRevoked() {
        return current().revoked();
    }

    /** Whether it's an emulator, and whether that's declared or attested. */
    public Flag isEmulator() {
        return current().emulator();
    }

    /** Whether it's rooted or jailbroken, and whether that's declared or attested. */
    public Flag isRooted() {
        return current().rooted();
    }
}
