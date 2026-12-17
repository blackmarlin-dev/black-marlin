package dev.blackmarlin.bench;

import dev.blackmarlin.core.Marlin;

/** The benchmark app. No request logging: the run measures the engine and pipeline, not the console. */
public final class Main {
    void main(String[] args) {
        Marlin.create(BenchModule.class, args).listen();
    }
}
