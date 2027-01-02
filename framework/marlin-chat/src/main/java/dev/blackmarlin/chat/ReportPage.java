package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.List;

/**
 * A page of reports for moderators.
 *
 * @param reports the reports, open ones oldest first, others newest first
 * @param next    the {@code after} for the next page, or null on the last
 */
public record ReportPage(@NotNull List<ReportView> reports, String next) {

    public ReportPage {
        reports = List.copyOf(reports);
    }
}
