package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class TrustedProxiesTest {

    private final TrustedProxies proxies = TrustedProxies.of(List.of("10.0.0.0/8", "192.168.1.5", "fd00::/8"));

    @Test
    void withoutTrustedProxiesTheHeaderIsIgnored() {
        assertEquals("10.1.2.3", TrustedProxies.NONE.clientAddress("10.1.2.3", List.of("203.0.113.7")));
    }

    @Test
    void anUntrustedPeerCantClaimAnotherAddress() {
        assertEquals("198.51.100.1", proxies.clientAddress("198.51.100.1", List.of("203.0.113.7")));
    }

    @Test
    void theRightMostUntrustedAddressIsTheClient() {
        // The client sent a fake first hop; the proxies appended the real one.
        assertEquals("203.0.113.7", proxies.clientAddress("10.0.0.2",
            List.of("6.6.6.6, 203.0.113.7, 10.0.0.9")));
        assertEquals("203.0.113.7", proxies.clientAddress("10.0.0.2", List.of("6.6.6.6", "203.0.113.7")));
    }

    @Test
    void ipv6AndMappedAddressesWork() {
        assertEquals("2001:db8::1", proxies.clientAddress("fd00::1", List.of("2001:db8::1")));
        assertEquals("203.0.113.7", proxies.clientAddress("::ffff:10.0.0.2", List.of("203.0.113.7")));
    }

    @Test
    void garbageStopsAtTheLastAddressAProxyVouchedFor() {
        assertEquals("10.0.0.9", proxies.clientAddress("10.0.0.2", List.of("not-an-ip, 10.0.0.9")));
        assertEquals("10.0.0.2", proxies.clientAddress("10.0.0.2", List.of()));
    }

    @Test
    void entriesAreChecked() {
        IllegalStateException name = assertThrows(IllegalStateException.class, () -> TrustedProxies.of(List.of("proxy.local")));
        assertTrue(name.getMessage().contains("names aren't looked up"), name.getMessage());
        IllegalStateException bits = assertThrows(IllegalStateException.class, () -> TrustedProxies.of(List.of("10.0.0.0/33")));
        assertTrue(bits.getMessage().contains("0 to 32"), bits.getMessage());
    }
}
