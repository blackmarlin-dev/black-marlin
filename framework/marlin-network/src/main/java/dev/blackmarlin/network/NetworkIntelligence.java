package dev.blackmarlin.network;

/**
 * Says whether an address is a VPN, a proxy or a hosting provider (ADR 0059). None ships with
 * Marlin, because good lists are paid (IPinfo, IP2Proxy, MaxMind Anonymous IP); provide one and
 * marlin-network uses it for {@code NetworkContext.isVpn()}, {@code isProxy()} and
 * {@code isHosting()}:
 *
 * <pre>{@code
 * @Provides
 * static NetworkIntelligence intelligence(IpinfoClient ipinfo) {
 *     return ip -> ipinfo.privacy(ip).map(p -> new Verdict(p.vpn(), p.proxy(), p.hosting())).orElse(Verdict.UNKNOWN);
 * }
 * }</pre>
 *
 * <p>It's asked at most once per request, when something reads the network, on the request's
 * thread: keep answers cached, and return {@link Verdict#UNKNOWN} rather than wait on a slow
 * service. A provider that throws counts as unknown.
 */
@FunctionalInterface
public interface NetworkIntelligence {

    /**
     * What the provider knows about one address.
     *
     * @param vpn     a VPN exit, or null when unknown
     * @param proxy   an open or anonymous proxy, or null when unknown
     * @param hosting a hosting provider or data centre, or null when unknown
     */
    record Verdict(Boolean vpn, Boolean proxy, Boolean hosting) {

        /** Nothing known. */
        public static final Verdict UNKNOWN = new Verdict(null, null, null);
    }

    /**
     * Looks an address up.
     *
     * @param ip the caller's address, such as {@code 41.58.0.1}
     * @return what's known, never null
     */
    Verdict lookup(String ip);
}
