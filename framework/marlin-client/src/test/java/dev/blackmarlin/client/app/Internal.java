package dev.blackmarlin.client.app;

import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.client.HttpClient;

/** A service of our own that accepts the same tokens: forward-authorization is on in application-test.yml. */
@HttpClient("internal")
public interface Internal {

    @Get("/whoami")
    String whoami();
}
