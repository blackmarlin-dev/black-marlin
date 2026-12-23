package dev.blackmarlin.core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The device and network contexts outside a request, and snapshots carried into later work (ADR 0059). */
class ClientContextTest {

    @Test
    void outsideARequestNothingIsKnownAndNothingIsNull() {
        ClientContext client = new ClientContext(new DeviceContext(), new NetworkContext());
        assertSame(Device.NONE, client.device().current());
        assertFalse(client.device().known());
        assertTrue(client.device().id().isEmpty());
        assertSame(Network.NONE, client.network().current());
        assertEquals("", client.network().ip());
        assertFalse(client.network().isTor().known());
    }

    @Test
    void aSnapshotIsWhatTheContextsReportInsideRestore() throws Exception {
        ClientContext client = new ClientContext(new DeviceContext(), new NetworkContext());
        Device phone = new Device("d1", "Pixel 8", "android", "15", "2.1.0", "Pixel 8", "Google", "Africa/Lagos", "en-NG", true,
            false, false, Flag.declared(false), null, null, null);
        ClientContext.Snapshot snapshot = new ClientContext.Snapshot(phone, Network.ofAddress("2001:db8::1"));
        String seen = client.restore(snapshot, () -> client.device().name().orElseThrow() + " " + client.network().version());
        assertEquals("Pixel 8 6", seen);
        assertSame(Device.NONE, client.device().current(), "only inside restore");
    }

    @Test
    void flagsSayWhetherTheClientCouldHaveMadeThemUp() {
        assertFalse(Flag.declared(true).confirmed());
        assertTrue(Flag.lookedUp(true).confirmed());
        assertFalse(Flag.UNKNOWN.known());
        assertEquals(4, Network.ofAddress("192.0.2.7").version());
    }
}
