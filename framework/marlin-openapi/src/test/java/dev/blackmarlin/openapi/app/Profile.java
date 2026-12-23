package dev.blackmarlin.openapi.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;

@Controller("/profile")
public class Profile {

    public record Me(String name) {
    }

    @Get
    public Me me() {
        return new Me("Ada");
    }

    @Get("/terms")
    @Public
    public String terms() {
        return "Be kind.";
    }
}
