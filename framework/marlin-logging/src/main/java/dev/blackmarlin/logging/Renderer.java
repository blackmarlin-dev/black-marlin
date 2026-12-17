package dev.blackmarlin.logging;

import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.time.Instant;

/**
 * Turns events into output: readable text ({@link ConsoleRenderer}) or one JSON object per line
 * ({@link JsonRenderer}), chosen with {@code marlin.log.format}. Callers render under a lock.
 */
sealed interface Renderer permits ConsoleRenderer, JsonRenderer {

    /** A renderer of the same kind with new settings. */
    Renderer with(LogSettings settings);

    String event(LogEvent event);

    String request(Level level, RequestLog request, Instant time);

    String banner(StartupBanner banner, Instant time);

    /** Output for a line whose values couldn't be turned into text, such as a throwing toString(). */
    String unformattable(String fallback, RuntimeException error);

    /** The renderer for {@code settings}, reusing {@code current} when the format didn't change. */
    static Renderer forSettings(Renderer current, LogSettings settings, java.time.ZoneId zone) {
        if (settings.json()) {
            return current instanceof JsonRenderer ? current.with(settings) : new JsonRenderer(settings);
        }
        return current instanceof ConsoleRenderer ? current.with(settings) : new ConsoleRenderer(settings, zone);
    }
}
