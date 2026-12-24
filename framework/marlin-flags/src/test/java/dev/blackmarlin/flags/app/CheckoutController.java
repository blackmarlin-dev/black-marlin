package dev.blackmarlin.flags.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.flags.Flag;
import dev.blackmarlin.flags.Flags;
import java.util.List;

/** Business logic behind flags: a flagged route, and one that asks twice in a request. */
@Public
@Controller("/checkout")
public class CheckoutController {

    public record Twice(boolean first, boolean second) {
    }

    private final Flags flags;
    private final Toggle toggle;

    public CheckoutController(Flags flags, Toggle toggle) {
        this.flags = flags;
        this.toggle = toggle;
    }

    @Get("/v2")
    @Flag("new-checkout")
    public String v2() {
        return "v2";
    }

    /** Changes the flag between two questions: the request keeps its first answer. */
    @Get("/twice")
    public Twice twice() {
        boolean first = flags.on("beta-banner");
        toggle.flip();
        return new Twice(first, flags.on("beta-banner"));
    }

    @Get("/off")
    @Flag("never-set")
    public List<String> off() {
        return List.of();
    }
}
