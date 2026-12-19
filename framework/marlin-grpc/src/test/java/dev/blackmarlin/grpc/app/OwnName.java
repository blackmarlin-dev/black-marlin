package dev.blackmarlin.grpc.app;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.access.Rule;
import dev.blackmarlin.grpc.app.proto.HelloRequest;

/** Callers may only ask about themselves. */
public class OwnName implements Rule<HelloRequest> {

    @Override
    public boolean allows(Principal caller, HelloRequest request) {
        return caller.subject().equals(request.getName());
    }
}
