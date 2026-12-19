package dev.blackmarlin.ops.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.http.HttpStatusException;

/** A slower route that sometimes fails, so the ops view has latency and errors to show. */
@Controller("/reports")
public class ReportsController {

    @Public
    @Get("/{id}")
    public String report(@Param("id") long id) throws InterruptedException {
        Thread.sleep(id % 7 * 20);
        if (id % 13 == 0) {
            throw new HttpStatusException(500, "report " + id + " failed");
        }
        return "report " + id;
    }
}
