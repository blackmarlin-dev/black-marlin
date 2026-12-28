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
 * @param inMessage how many of the first key-values the message already shows, such as an audit
 *                  event's action and outcome; the console leaves them out, JSON keeps them
 * @param traceId   the W3C trace id of the work it was logged in (ADR 0076), or {@code null}
 * @param spanId    that work's span id, or {@code null}
 */
record LogEvent(Instant time, Level level, String logger, String message, Throwable error,
                List<Map.Entry<String, Object>> keyValues, String requestId, String thread, int inMessage,
                String traceId, String spanId) {

    LogEvent {
        message = message == null ? "" : message;
        keyValues = List.copyOf(keyValues);
        inMessage = Math.clamp(inMessage, 0, keyValues.size());
    }

    LogEvent(Instant time, Level level, String logger, String message, Throwable error,
             List<Map.Entry<String, Object>> keyValues, String requestId, String thread, int inMessage) {
        this(time, level, logger, message, error, keyValues, requestId, thread, inMessage, null, null);
    }

    LogEvent(Instant time, Level level, String logger, String message, Throwable error,
             List<Map.Entry<String, Object>> keyValues, String requestId, String thread) {
        this(time, level, logger, message, error, keyValues, requestId, thread, 0);
    }

    LogEvent(Instant time, Level level, String logger, String message, Throwable error,
             List<Map.Entry<String, Object>> keyValues, String requestId) {
        this(time, level, logger, message, error, keyValues, requestId, null);
    }
}
