package dev.blackmarlin.cache.app;

import dev.blackmarlin.annotations.Changes;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Reads;
import dev.blackmarlin.annotations.Roles;
import java.util.List;

/** Routes only admins may call: their tags and paths go only to admins' streams. */
@Roles("ADMIN")
@Controller("/reports")
public class ReportsController {

    @Get
    @Reads("reports")
    public List<String> reports() {
        return List.of("december");
    }

    @Post
    @Changes("reports")
    public List<String> run() {
        return List.of("december", "january");
    }
}
