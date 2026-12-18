package dev.blackmarlin.queue;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How long a failed job waits before its next attempt: {@code exponential 1s} (1s, 2s, 4s, ...
 * up to an hour, with up to 10% added at random so retries don't arrive together), {@code fixed 30s},
 * or {@code none}. A bare duration such as {@code 5s} is exponential.
 */
record Backoff(boolean exponential, Duration base) {

    static final Duration MAX = Duration.ofHours(1);
    private static final Pattern TEXT = Pattern.compile("(?:(exponential|fixed)\\s+)?(.+)");

    /** Parses {@code text}; null when it isn't a backoff. */
    static Backoff parse(String text) {
        String t = text.strip().toLowerCase(Locale.ROOT);
        if (t.equals("none")) {
            return new Backoff(false, Duration.ZERO);
        }
        Matcher m = TEXT.matcher(t);
        if (!m.matches()) {
            return null;
        }
        Duration d = Durations.parse(m.group(2));
        return d == null ? null : new Backoff(!"fixed".equals(m.group(1)), d);
    }

    /** The wait before attempt {@code failedAttempt + 1}. */
    Duration after(int failedAttempt) {
        if (!exponential || base.isZero()) {
            return base;
        }
        long millis = base.toMillis();
        for (int i = 1; i < failedAttempt && millis < MAX.toMillis(); i++) {
            millis *= 2;
        }
        millis = Math.min(millis, MAX.toMillis());
        return Duration.ofMillis(millis + ThreadLocalRandom.current().nextLong(millis / 10 + 1));
    }

    /** Durations as written in config and annotations: 500ms, 30s, 5m, 2h, 1d, or ISO-8601. */
    static final class Durations {
        private static final Pattern SHORT = Pattern.compile("(\\d+)\\s*(ms|s|m|h|d)");

        private Durations() {
        }

        static Duration parse(String text) {
            String t = text.strip().toLowerCase(Locale.ROOT);
            Matcher m = SHORT.matcher(t);
            if (m.matches()) {
                long n = Long.parseLong(m.group(1));
                return switch (m.group(2)) {
                    case "ms" -> Duration.ofMillis(n);
                    case "s" -> Duration.ofSeconds(n);
                    case "m" -> Duration.ofMinutes(n);
                    case "h" -> Duration.ofHours(n);
                    default -> Duration.ofDays(n);
                };
            }
            try {
                return Duration.parse(text.strip().toUpperCase(Locale.ROOT));
            } catch (DateTimeParseException e) {
                return null;
            }
        }
    }
}
