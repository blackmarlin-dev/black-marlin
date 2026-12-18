package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.core.Marlin;

/** The Marlin app for the cross-framework benchmark. No request logging. */
public final class Main {
    void main(String[] args) {
        Marlin.create(BenchModule.class, args).listen();
    }
}
