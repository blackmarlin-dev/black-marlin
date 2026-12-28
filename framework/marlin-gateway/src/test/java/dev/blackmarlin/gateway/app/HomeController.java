package dev.blackmarlin.gateway.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;

/** The app's own route, beside the gateway's. */
@Controller("/home")
@Public
public final class HomeController {

    @Get
    public String home() {
        return "home";
    }
}
