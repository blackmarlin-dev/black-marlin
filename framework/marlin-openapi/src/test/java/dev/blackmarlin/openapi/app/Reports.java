package dev.blackmarlin.openapi.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.http.Download;

@Controller("/reports")
@Public
public class Reports {

    public record Summary(String title) {
    }

    @Get("/latest.pdf")
    public Download latest() {
        return Download.bytes(new byte[0], "application/pdf");
    }

    @Get("/latest")
    public Summary summary() {
        return new Summary("Q4");
    }
}
