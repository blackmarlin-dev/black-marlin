package dev.blackmarlin.testing.configured;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import java.util.Map;

@Public
@Controller("/ping")
public class PingController {

    @Get
    public Map<String, String> ping() {
        return Map.of("reply", "pong");
    }
}
