package dev.blackmarlin.security.app;

import static dev.blackmarlin.annotations.Match.ALL;
import static dev.blackmarlin.annotations.Match.ANY;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Permission;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.SecondFactor;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;
import java.util.Map;

/** Every kind of access rule, for the tests. */
@Controller("/orders")
@Authenticated
public class OrdersController {

    @Get
    @Public
    public List<String> list() {
        return List.of("o-1");
    }

    @Get("/{id}")
    public Map<String, String> get(@Param String id, @CurrentUser Principal caller) {
        return Map.of("id", id, "caller", caller.subject());
    }

    @Delete("/{id}")
    @Roles({"ADMIN", "SUPPORT"})
    public void delete(@Param String id) {
    }

    @Post("/{id}/refund")
    @Permission(value = {"orders:read", "orders:refund"}, match = ALL)
    public void refund(@Param String id) {
    }

    @Post("/{id}/audit")
    @Roles(value = {"ADMIN", "AUDITOR"}, match = ALL)
    @Permission("orders:read")
    public void audit(@Param String id) {
    }

    @Get("/{id}/invoice")
    @Permission(value = "orders:read-any", rule = OwnsOrder.class, match = ANY)
    public Map<String, String> invoice(@Param String id) {
        return Map.of("order", id);
    }

    @Post("/{id}/cancel")
    @Permission(value = "orders:cancel", rule = OwnsOrder.class, match = ALL)
    public void cancel(@Param String id) {
    }

    @Post("/{id}/payout")
    @Permission("orders:refund")
    @SecondFactor(within = "PT10M")
    public void payout(@Param String id) {
    }
}
