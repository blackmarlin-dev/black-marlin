package dev.blackmarlin.network;

import java.time.Instant;

/**
 * One account seen on one IP address from one device (ADR 0059).
 *
 * @param id         the row's id
 * @param accountId  the signed-in caller's subject
 * @param deviceId   the marlin-devices device, or empty when there was none
 * @param ip         the address
 * @param version    4 or 6
 * @param details    what the IP database files said, when last seen
 * @param tor        a Tor exit when last seen, or null when unknown
 * @param vpn        from a NetworkIntelligence provider, or null
 * @param proxy      from a NetworkIntelligence provider, or null
 * @param hosting    from a NetworkIntelligence provider, or null
 * @param firstSeen  the first request
 * @param lastSeen   the latest, to within {@code marlin.network.touch-every}
 * @param count      requests, counted at most once per {@code touch-every}
 */
public record Sighting(String id, String accountId, String deviceId, String ip, int version, IpDetails details, Boolean tor,
                       Boolean vpn, Boolean proxy, Boolean hosting, Instant firstSeen, Instant lastSeen, int count) {

    public Sighting {
        deviceId = deviceId == null ? "" : deviceId;
        details = details == null ? IpDetails.NONE : details;
    }
}
