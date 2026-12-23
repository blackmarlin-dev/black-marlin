package dev.blackmarlin.core.client;

/**
 * What the app knows about the network the caller came from (ADR 0059). The IP is observed by the
 * server; the rest is looked up by marlin-network. Text is null and numbers are 0 when unknown.
 *
 * @param ip             the client's address, after trusted proxies; empty outside a request
 * @param version        4 or 6, or 0 when there's no address
 * @param asn            the autonomous system number, from the ASN database file
 * @param isp            the network's owner, such as {@code MTN Nigeria}
 * @param country        the IP's country, ISO 3166 alpha-2, from the city or country database file
 * @param region         the IP's region, from the city database file
 * @param city           the IP's city, from the city database file
 * @param tor            a Tor exit node, from the public exit list
 * @param vpn            a VPN, from a NetworkIntelligence provider
 * @param proxy          a proxy, from a NetworkIntelligence provider
 * @param hosting        a hosting provider or data centre, from a NetworkIntelligence provider
 * @param newForAccount  the signed-in account's first request from this IP
 */
public record Network(String ip, int version, long asn, String isp, String country, String region, String city, Flag tor,
                      Flag vpn, Flag proxy, Flag hosting, boolean newForAccount) {

    /** Nothing known. */
    public static final Network NONE = new Network("", 0, 0, null, null, null, null, Flag.UNKNOWN, Flag.UNKNOWN,
        Flag.UNKNOWN, Flag.UNKNOWN, false);

    public Network {
        ip = ip == null ? "" : ip;
        tor = tor == null ? Flag.UNKNOWN : tor;
        vpn = vpn == null ? Flag.UNKNOWN : vpn;
        proxy = proxy == null ? Flag.UNKNOWN : proxy;
        hosting = hosting == null ? Flag.UNKNOWN : hosting;
    }

    /** The IP alone, observed, with its version. */
    public static Network ofAddress(String ip) {
        String address = ip == null ? "" : ip;
        int version = address.isEmpty() ? 0 : address.indexOf(':') >= 0 ? 6 : 4;
        return new Network(address, version, 0, null, null, null, null, null, null, null, null, false);
    }
}
