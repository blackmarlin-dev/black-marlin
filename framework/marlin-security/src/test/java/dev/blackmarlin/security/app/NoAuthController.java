package dev.blackmarlin.security.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;

@Controller
public class NoAuthController {

    @Get("/secret")
    @Authenticated
    public String secret() {
        return "s";
    }
}
