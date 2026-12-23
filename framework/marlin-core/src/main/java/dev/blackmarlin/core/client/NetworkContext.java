package dev.blackmarlin.core.client;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.RequestScope;
import java.util.Optional;
import java.util.function.Function;

/**
 * The network the caller came from, for business logic (ADR 0059). The IP and its version are
 * always known in a request, observed by the server (after {@code marlin.server.trusted-proxies}).
 * With marlin-network ({@code marlin add network}), the ASN, ISP, country and Tor are looked up
 * too. Outside a request, {@link #current()} is {@link Network#NONE}, never null.
 */
public final class NetworkContext {

    private static final String ATTRIBUTE = "marlin.client.network";

    private volatile Function<Context, Network> resolver = ctx -> Network.ofAddress(ctx.clientAddress());

    /** Where lookups come from; marlin-network connects itself as the app starts. */
    public void connect(Function<Context, Network> resolver) {
        this.resolver = resolver;
    }

    /** The network, looked up once per request. */
    public Network current() {
        ClientContext.Snapshot restored = ClientContext.restored();
        if (restored != null) {
            return restored.network();
        }
        Optional<Context> found = RequestScope.find();
        if (found.isEmpty()) {
            return Network.NONE;
        }
        Context ctx = found.get();
        Network known = ctx.attribute(ATTRIBUTE);
        if (known == null) {
            Network resolved = resolver.apply(ctx);
            known = resolved == null ? Network.ofAddress(ctx.clientAddress()) : resolved;
            ctx.attribute(ATTRIBUTE, known);
        }
        return known;
    }

    public String ip() {
        return current().ip();
    }

    /** 4 or 6; 0 outside a request. */
    public int version() {
        return current().version();
    }

    public Optional<String> country() {
        return Optional.ofNullable(current().country());
    }

    public Optional<String> isp() {
        return Optional.ofNullable(current().isp());
    }

    public Flag isTor() {
        return current().tor();
    }

    public Flag isVpn() {
        return current().vpn();
    }

    public Flag isProxy() {
        return current().proxy();
    }

    public Flag isHosting() {
        return current().hosting();
    }

    /** The signed-in account's first request from this IP. */
    public boolean isNewForAccount() {
        return current().newForAccount();
    }
}
