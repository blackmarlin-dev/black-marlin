package dev.blackmarlin.core.http;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Whether a request came from this machine. The Dev UI's consoles (SQL and MongoDB) answer only such
 * requests, so a dev server bound to a network address still doesn't let other machines run them.
 */
public final class LocalRequests {

    private LocalRequests() {
    }

    /** Whether the request came from this machine, directly: a proxy's forwarded address counts too. */
    public static boolean fromThisMachine(Context ctx) {
        if (!loopback(ctx.remoteAddress())) {
            return false;
        }
        String forwarded = ctx.header("X-Forwarded-For").orElse("");
        for (String hop : forwarded.split(",")) {
            if (!hop.isBlank() && !loopback(hop.trim())) {
                return false;
            }
        }
        return true;
    }

    /** Whether a literal address is a loopback address. Names aren't looked up. */
    public static boolean loopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String host = address.startsWith("[") && address.endsWith("]") ? address.substring(1, address.length() - 1) : address;
        // Only literal addresses: a name here would mean a DNS lookup per request.
        if (!host.matches("[0-9a-fA-F:.%]+")) {
            return false;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
