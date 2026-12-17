package dev.blackmarlin.security.app;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.access.Rule;

/** The caller placed the order. */
public final class OwnsOrder implements Rule<String> {

    private final OrderBook orders;

    public OwnsOrder(OrderBook orders) {
        this.orders = orders;
    }

    @Override
    public boolean allows(Principal caller, String id) {
        return orders.ownerOf(id).map(caller.subject()::equals).orElse(false);
    }
}
