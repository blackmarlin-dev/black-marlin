package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.List;

/**
 * A report with what moderators need to decide it.
 *
 * @param report the report
 * @param message the message as it is now; null once retention removed it
 * @param versions its earlier texts, oldest first, from edits and a delete
 */
public record ReportView(@NotNull Report report, ChatMessage message, @NotNull List<MessageVersion> versions) {
}
