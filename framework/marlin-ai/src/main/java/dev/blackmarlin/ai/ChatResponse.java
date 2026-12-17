package dev.blackmarlin.ai;

/** A model's reply. */
public record ChatResponse(Message message, StopReason stopReason, Usage usage) {
}
