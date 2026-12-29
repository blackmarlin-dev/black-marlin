package dev.blackmarlin.sockets;

import io.helidon.webserver.ProtocolConfigs;
import io.helidon.webserver.http1.spi.Http1UpgradeProvider;
import io.helidon.webserver.http1.spi.Http1Upgrader;

/**
 * Found by Helidon through the service loader; it makes an upgrader only for a server that
 * marlin-sockets added {@link SocketProtocolConfig} to.
 */
public final class SocketUpgradeProvider implements Http1UpgradeProvider<SocketProtocolConfig> {

    /** For the service loader. */
    public SocketUpgradeProvider() {
    }

    @Override
    public String protocolType() {
        return SocketProtocolConfig.TYPE;
    }

    @Override
    public Class<SocketProtocolConfig> protocolConfigType() {
        return SocketProtocolConfig.class;
    }

    @Override
    public Http1Upgrader create(SocketProtocolConfig config, ProtocolConfigs configs) {
        return new SocketUpgrader(config.ws());
    }
}
