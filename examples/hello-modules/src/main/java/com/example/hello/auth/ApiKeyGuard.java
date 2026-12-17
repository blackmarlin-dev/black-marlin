package com.example.hello.auth;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpStatusException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

/** Requires the {@code X-Api-Key} header to match {@code app.api-key} (set API_KEY in .env). */
@Injectable
public class ApiKeyGuard implements Guard {

    private final byte[] expected;

    public ApiKeyGuard(Config config) {
        this.expected = config.require("app.api-key").getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean canActivate(Context ctx) {
        String given = ctx.header("X-Api-Key").orElseThrow(() -> HttpStatusException.unauthorized("Missing X-Api-Key header"));
        return MessageDigest.isEqual(expected, given.getBytes(StandardCharsets.UTF_8));
    }
}
