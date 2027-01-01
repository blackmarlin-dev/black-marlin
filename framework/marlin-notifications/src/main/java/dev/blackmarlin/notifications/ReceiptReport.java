package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotNull;

/** What a client reports about a push it got: delivered to the device, or opened. */
public record ReceiptReport(@NotNull Receipt receipt) {
}
