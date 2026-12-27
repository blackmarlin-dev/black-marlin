package com.example.shelf;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.http.Middlewares;

/** Starts the app: `marlin dev` while developing, `marlin start prod` in production. */
public final class Main {

    void main(String[] args) {
        Marlin.create(AppModule.class, args)
            .use(Middlewares.requestLogger())
            .listen();
    }
}
