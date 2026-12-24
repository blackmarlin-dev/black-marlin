package dev.blackmarlin.webhooks;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Checks an endpoint's address before anything is sent to it. Subscribers choose the URL, so
 * without these checks they could make the app POST to its own network, such as a cloud metadata
 * service or an admin port on localhost.
 */
final class Addresses {

    private Addresses() {
    }

    /**
     * Why {@code url} can't receive webhooks, or null when it can.
     *
     * @param requireHttps   whether plain http is refused
     * @param allowPrivate   whether loopback and private network addresses are allowed
     * @param resolve        whether to look the host up; false checks only a literal address
     */
    static String problem(String url, boolean requireHttps, boolean allowPrivate, boolean resolve) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (java.net.URISyntaxException e) {
            return "\"" + url + "\" isn't a URL: " + e.getReason() + ".";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            return "A webhook endpoint is an https:// URL, not \"" + url + "\".";
        }
        if (scheme.equals("http") && requireHttps) {
            return "A webhook endpoint needs https://, so deliveries can't be read on the way. (Plain http is allowed in dev and"
                + " test, or with marlin.webhooks.require-https: false.)";
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return "\"" + url + "\" has no host. Use a URL such as https://example.com/webhooks.";
        }
        if (uri.getUserInfo() != null) {
            return "A webhook endpoint can't hold a user name or password; the signature proves who sent each delivery.";
        }
        if (allowPrivate) {
            return null;
        }
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        InetAddress[] addresses;
        try {
            if (literal(bare)) {
                addresses = new InetAddress[]{InetAddress.ofLiteral(bare)};
            } else if (!resolve) {
                return null;
            } else {
                addresses = InetAddress.getAllByName(bare);
            }
        } catch (UnknownHostException | IllegalArgumentException e) {
            return "The host " + bare + " can't be found. Check the URL.";
        }
        for (InetAddress address : addresses) {
            if (internal(address)) {
                return host + " is on a private network (" + address.getHostAddress() + "), so webhooks aren't sent there. Use a"
                    + " public address. (Private addresses are allowed in dev and test, or with"
                    + " marlin.webhooks.allow-private-addresses: true.)";
            }
        }
        return null;
    }

    private static boolean literal(String host) {
        return host.contains(":") || host.chars().allMatch(c -> c == '.' || c >= '0' && c <= '9');
    }

    /** Loopback, private, link-local, carrier-grade NAT, unique local, multicast or unspecified. */
    static boolean internal(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
            || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            return first == 0 || first == 100 && second >= 64 && second <= 127 || first == 192 && second == 0 && (b[2] & 0xff) == 0
                || first >= 240;
        }
        if (address instanceof Inet6Address) {
            // Unique local (fc00::/7), and IPv4 addresses written as IPv6 (::ffff:a.b.c.d, ::a.b.c.d).
            if ((b[0] & 0xfe) == 0xfc) {
                return true;
            }
            boolean zeros = true;
            for (int i = 0; i < 10; i++) {
                zeros &= b[i] == 0;
            }
            if (zeros && (b[10] == 0 && b[11] == 0 || (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff)) {
                try {
                    return internal(InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }
}
