package dev.blackmarlin.grpc.chain;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpStatusException;

/** Closed when the caller says so; asks who's calling when the caller says it's nobody. */
public class OpenHours implements Guard {

    @Override
    public boolean canActivate(Context ctx) {
        if (ctx.header("x-nobody").isPresent()) {
            throw new HttpStatusException(401, "Sign in first.");
        }
        return ctx.header("x-closed").isEmpty();
    }
}
