package dev.blackmarlin.openapi.app;

import dev.blackmarlin.annotations.ErrorStatus;

@ErrorStatus(value = 404, title = "Report not found", type = "https://acme.dev/errors/report-missing")
public class ReportMissing extends RuntimeException {
}
