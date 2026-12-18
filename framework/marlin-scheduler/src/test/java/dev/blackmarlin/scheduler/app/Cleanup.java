package dev.blackmarlin.scheduler.app;

import dev.blackmarlin.scheduler.Cron;
import dev.blackmarlin.scheduler.Every;
import dev.blackmarlin.scheduler.JobContext;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class Cleanup {

    public final List<JobContext> runs = new CopyOnWriteArrayList<>();

    @Every("${cleanup.every:100ms}")
    public void sweep(JobContext job) {
        runs.add(job);
    }

    @Cron(value = "0 0 3 * * *", zone = "Europe/Paris", name = "nightly-report")
    @Every(value = "7d", at = "6:30pm", zone = "Europe/Paris")
    public void nightly() {
    }
}
