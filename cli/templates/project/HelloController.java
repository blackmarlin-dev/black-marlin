package {{basePkg}}.hello;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Query;

@Controller("/hello")
public class HelloController {

    public record Greeting(String message) {
    }

    @Get
    public Greeting hello(@Query("name") String name) {
        return new Greeting("Hello, " + (name == null ? "world" : name) + "!");
    }
}
