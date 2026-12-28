package dev.blackmarlin.bench.gateway;

import dev.blackmarlin.core.Marlin;

/** The gateway: no routes of its own, one gateway route from run.sh's arguments. */
public final class Main {
    void main(String[] args) {
        Marlin.create(GatewayBenchModule.class, args).listen();
    }
}
