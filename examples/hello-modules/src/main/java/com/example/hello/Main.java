package com.example.hello;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.http.Middlewares;

/** Starts the app. Run it with {@code marlin dev}, or {@code marlin start prod} for production settings. */
public final class Main {

    void main(String[] args) {
        Marlin.create(AppModule.class, args)
            .globalPrefix("/api")
            .use(Middlewares.requestLogger())
            .listen();
    }
}
