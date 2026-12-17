package dev.blackmarlin.logging;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One log call from any of the three APIs, after level filtering.
 *
 * @param time      when it was logged
 * @param level     its severity
 * @param logger    the logger name, usually a class name
 * @param message   the formatted message
 * @param error     the exception logged with it, or {@code null}
 * @param keyValues SLF4J key-value pairs, in order
 * @param requestId the id of the request it was logged in, or {@code null} outside a request
 * @param thread    the name of the thread that logged it, or {@code null} when unknown
 */
record LogEvent(Instant time, Level level, String logger, String message, Throwable error,
                List<Map.Entry<String, Object>> keyValues, String requestId, String thread) {

    LogEvent {
        message = message == null ? "" : message;
        keyValues = List.copyOf(keyValues);
    }

    LogEvent(Instant time, Level level, String logger, String message, Throwable error,
             List<Map.Entry<String, Object>> keyValues, String requestId) {
        this(time, level, logger, message, error, keyValues, requestId, null);
    }
}
