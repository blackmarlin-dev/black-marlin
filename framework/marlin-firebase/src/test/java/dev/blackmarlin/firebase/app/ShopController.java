package dev.blackmarlin.firebase.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.UseGuards;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.firebase.AppCheck;
import dev.blackmarlin.firebase.FirebaseUser;
import dev.blackmarlin.firebase.LimitedUseAppCheck;

@Controller("/")
public class ShopController {

    public record Me(String subject, String uid, String email, String provider) {
    }

    public record Accepted(String app) {
    }

    @Authenticated
    @Get("/me")
    public Me me(@CurrentUser Principal caller) {
        FirebaseUser user = FirebaseUser.of(caller).orElseThrow();
        return new Me(caller.subject(), user.uid(), user.email(), user.signInProvider());
    }

    @Roles("admin")
    @Get("/admin")
    public String admin() {
        return "ok";
    }

    @Public
    @UseGuards(AppCheck.class)
    @Post("/orders")
    public Accepted order(Context ctx) {
        return new Accepted(AppCheck.app(ctx).orElseThrow());
    }

    @Public
    @UseGuards(LimitedUseAppCheck.class)
    @Post("/payments")
    public Accepted pay(Context ctx) {
        return new Accepted(AppCheck.app(ctx).orElseThrow());
    }
}
