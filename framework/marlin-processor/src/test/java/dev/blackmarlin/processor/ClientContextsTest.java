package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The caller's device and network (ADR 0059) are injectable anywhere, installed or not. */
class ClientContextsTest {

    @Test
    void providersInjectTheDeviceNetworkAndClientContexts() {
        String imports = """
            package shop;

            import dev.blackmarlin.annotations.*;
            import dev.blackmarlin.annotations.Module;
            import dev.blackmarlin.core.client.*;
            """;
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", imports + "@Module(providers = Transfers.class) public final class AppModule {}");
        sources.put("shop.Transfers", imports + """
            public class Transfers {
                private final DeviceContext device;
                private final NetworkContext network;
                private final ClientContext client;
                public Transfers(DeviceContext device, NetworkContext network, ClientContext client) {
                    this.device = device;
                    this.network = network;
                    this.client = client;
                }
                public boolean hold() { return device.isNew() || network.isTor().value() || client.snapshot() == null; }
            }
            """);
        Compilation c = Compilation.compile(sources);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("dev.blackmarlin.core.client.DeviceContext"), wiring);
    }
}
