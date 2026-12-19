package dev.blackmarlin.ops.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;

@Controller("/hello")
public class HelloController {

    @Public
    @Get("/{name}")
    public String hello(@Param("name") String name) {
        return "hello " + name;
    }
}
