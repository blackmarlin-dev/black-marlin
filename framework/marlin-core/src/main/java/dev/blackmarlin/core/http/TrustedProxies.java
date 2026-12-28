package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * The proxies whose {@code X-Forwarded-For} header the app believes, from
 * {@code marlin.server.trusted-proxies}: addresses or CIDR ranges such as {@code 10.0.0.0/8}.
 * Without them, {@link Context#clientAddress()} is the connection's address, because any caller
 * can send the header.
 */
public final class TrustedProxies {

    private record Range(byte[] network, int bits) {
        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false;
            }
            int full = bits / 8;
            for (int i = 0; i < full; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int rest = bits % 8;
            if (rest == 0) {
                return true;
            }
            int mask = 0xFF << (8 - rest) & 0xFF;
            return (address[full] & mask) == (network[full] & mask);
        }
    }

    /** No proxy is trusted. */
    public static final TrustedProxies NONE = new TrustedProxies(List.of());

    private final List<Range> ranges;

    private TrustedProxies(List<Range> ranges) {
        this.ranges = ranges;
    }

    public static TrustedProxies fromConfig(Config config) {
        return of(config.getList("marlin.server.trusted-proxies"));
    }

    /** Proxies from addresses and CIDR ranges, such as {@code 127.0.0.1}, {@code 10.0.0.0/8} or {@code fd00::/8}. */
    public static TrustedProxies of(List<String> entries) {
        List<Range> ranges = new ArrayList<>();
        for (String entry : entries) {
            String[] parts = entry.strip().split("/", 2);
            byte[] network = parse(parts[0]);
            if (network == null) {
                throw new IllegalStateException("marlin.server.trusted-proxies has '" + entry + "', which isn't an IP address"
                    + " or CIDR range. Use addresses such as 10.0.0.5, or ranges such as 10.0.0.0/8; names aren't looked up.");
            }
            int bits = network.length * 8;
            if (parts.length == 2) {
                try {
                    bits = Integer.parseInt(parts[1]);
                } catch (NumberFormatException e) {
                    bits = -1;
                }
                if (bits < 0 || bits > network.length * 8) {
                    throw new IllegalStateException("marlin.server.trusted-proxies has '" + entry + "', whose prefix length must"
                        + " be 0 to " + network.length * 8 + ".");
                }
            }
            ranges.add(new Range(network, bits));
        }
        return new TrustedProxies(List.copyOf(ranges));
    }

    /**
     * The client's address: {@code remote} unless it's a trusted proxy, then the right-most
     * address in {@code X-Forwarded-For} that isn't one.
     */
    public String clientAddress(String remote, List<String> forwardedFor) {
        if (ranges.isEmpty() || !trusted(remote)) {
            return remote;
        }
        List<String> hops = new ArrayList<>();
        for (String header : forwardedFor) {
            for (String hop : header.split(",")) {
                if (!hop.isBlank()) {
                    hops.add(hop.strip());
                }
            }
        }
        String client = remote;
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            if (parse(hop) == null) {
                return client;                       // garbage: stop at the last address a proxy vouched for
            }
            client = hop;
            if (!trusted(hop)) {
                return hop;
            }
        }
        return client;
    }

    /** Whether {@code address} is one of {@code marlin.server.trusted-proxies}, whose forwarding headers count. */
    public boolean trusts(String address) {
        return !ranges.isEmpty() && trusted(address);
    }

    private boolean trusted(String address) {
        byte[] bytes = parse(address);
        return bytes != null && ranges.stream().anyMatch(r -> r.contains(bytes));
    }

    /** An IP literal's bytes, or null; never a DNS lookup. */
    private static byte[] parse(String text) {
        String s = text.strip();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        boolean v4 = s.matches("\\d{1,3}(\\.\\d{1,3}){3}");
        boolean v6 = s.contains(":") && s.matches("[0-9A-Fa-f:.]+");
        if (!v4 && !v6) {
            return null;
        }
        try {
            byte[] bytes = InetAddress.getByName(s).getAddress();
            if (bytes.length == 16 && isV4Mapped(bytes)) {
                return java.util.Arrays.copyOfRange(bytes, 12, 16);
            }
            return bytes;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return b[10] == (byte) 0xFF && b[11] == (byte) 0xFF;
    }
}
