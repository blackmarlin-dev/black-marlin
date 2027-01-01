package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;

/** Holds every notification but urgent ones until {@code until}; they're sent when it ends. */
public record Snooze(@NotNull Instant until) {
}
