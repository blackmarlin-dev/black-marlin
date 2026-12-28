package dev.blackmarlin.events.app;

/** An event whose listener emits it again: a cycle. */
public record Ping(int n) {
}
