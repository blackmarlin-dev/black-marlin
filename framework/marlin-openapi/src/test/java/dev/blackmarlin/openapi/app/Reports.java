package dev.blackmarlin.openapi.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Form;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Reads;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.SecondFactor;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.EventStream;
import dev.blackmarlin.core.http.Response;
import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.core.http.View;

@Controller("/reports")
@Public
public class Reports {

    public enum Period { DAILY, MONTHLY }

    public record Summary(String title, Period period) implements Rendering {
    }

    @Get("/latest.pdf")
    public Download latest() {
        return Download.bytes(new byte[0], "application/pdf");
    }

    public record NewReport(String title, Upload file) {
    }

    /** Either the report, or where it is in the queue. */
    public sealed interface Rendering permits Summary, Queued {
    }

    public record Queued(int position) implements Rendering {
    }

    @Post("/render")
    public Rendering render() {
        return new Queued(3);
    }

    @Post
    @Status(201)
    public Summary upload(@Form NewReport form) {
        return new Summary(form.title(), Period.DAILY);
    }

    /** Done now, or queued and done later (ADR 0075). */
    @Get("/archive")
    @Status({200, 202, 303})
    public Response<Summary> archive() {
        return Response.ok(new Summary("Q3", Period.MONTHLY));
    }

    @Get("/latest")
    @Reads("reports")
    public Summary summary() throws ReportMissing, ArchiveMissing {
        return new Summary("Q4", Period.MONTHLY);
    }

    @Get("/payouts")
    @Roles("FINANCE")
    @SecondFactor(within = "PT10M")
    public Summary payouts() throws ReportMissing {
        return new Summary("payouts", Period.DAILY);
    }

    @Get("/progress")
    public void progress(EventStream stream) {
        stream.send("started", "Q4");
    }

    @Get("/dashboard")
    public View dashboard() {
        return View.of("reports/dashboard");
    }
}
