package com.example.support;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.http.Middlewares;

/**
 * Starts the support agent. Without ANTHROPIC_API_KEY it runs a scripted demo model, so it works
 * offline. Try:
 *
 * <pre>
 * curl -X POST localhost:6275/support/ask -H 'Content-Type: application/json' \
 *   -d '{"question":"Where is order 5b1f6c2e-0d4a-4f8e-9c1b-7a2d3e4f5a60?"}'
 * </pre>
 */
public final class Main {

    void main(String[] args) {
        Marlin.create(AppModule.class, args)
            .use(Middlewares.requestLogger())
            .listen();
    }
}
