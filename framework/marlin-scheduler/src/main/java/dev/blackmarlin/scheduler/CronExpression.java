package dev.blackmarlin.scheduler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A parsed cron expression: see {@link Cron} for the syntax. {@link #next} finds the next time it
 * matches in a time zone. A local time skipped by a daylight-saving change runs at the same time
 * after the change; one repeated by it runs once.
 */
public final class CronExpression {

    private static final Map<String, String> MACROS = Map.of(
        "@yearly", "0 0 0 1 1 *", "@annually", "0 0 0 1 1 *", "@monthly", "0 0 0 1 * *",
        "@weekly", "0 0 0 * * 0", "@daily", "0 0 0 * * *", "@midnight", "0 0 0 * * *", "@hourly", "0 0 * * * *");
    private static final List<String> MONTHS = List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final List<String> DAYS = List.of("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT");

    private final String text;
    private final BitSet seconds;
    private final BitSet minutes;
    private final BitSet hours;
    private final BitSet days;
    private final BitSet months;
    private final BitSet weekdays;
    private final boolean lastDay;
    private final boolean anyDay;
    private final boolean anyWeekday;

    private CronExpression(String text, String[] f) {
        this.text = text;
        seconds = field(f[0], 0, 59, null, "second", false);
        minutes = field(f[1], 0, 59, null, "minute", false);
        hours = field(f[2], 0, 23, null, "hour", false);
        lastDay = f[3].equalsIgnoreCase("L");
        days = lastDay ? new BitSet() : field(f[3], 1, 31, null, "day of month", true);
        months = field(f[4], 1, 12, MONTHS, "month", false);
        BitSet weekdays = field(f[5], 0, 7, DAYS, "day of week", true);
        if (weekdays.get(7)) {
            weekdays.set(0);   // 7 is Sunday too
            weekdays.clear(7);
        }
        this.weekdays = weekdays;
        anyDay = f[3].equals("*") || f[3].equals("?");
        anyWeekday = f[5].equals("*") || f[5].equals("?");
    }

    /**
     * Parses {@code expression}.
     *
     * @throws IllegalArgumentException saying what's wrong and how it should look
     */
    public static CronExpression parse(String expression) {
        String text = expression.strip();
        String expanded = MACROS.getOrDefault(text.toLowerCase(Locale.ROOT), text);
        if (expanded.startsWith("@")) {
            throw new IllegalArgumentException("\"" + text + "\" isn't a cron macro. Use @hourly, @daily, @weekly, @monthly or @yearly.");
        }
        String[] fields = expanded.split("\\s+");
        if (fields.length == 5) {
            fields = ("0 " + expanded).split("\\s+");
        } else if (fields.length != 6) {
            throw new IllegalArgumentException("\"" + text + "\" has " + fields.length + " fields. Use six (second minute hour"
                + " day-of-month month day-of-week), such as \"0 0 3 * * *\" for 03:00 every day, or Unix cron's five.");
        }
        return new CronExpression(text, fields);
    }

    /** The next time after {@code after} that this expression matches, in {@code after}'s zone; empty when it never does. */
    public Optional<ZonedDateTime> next(ZonedDateTime after) {
        LocalDateTime t = after.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        LocalDateTime limit = t.plusYears(9);   // long enough for 29 February
        while (t.isBefore(limit)) {
            if (!months.get(t.getMonthValue())) {
                t = t.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay();
            } else if (!day(t.toLocalDate())) {
                t = t.toLocalDate().plusDays(1).atStartOfDay();
            } else if (!hours.get(t.getHour())) {
                t = t.truncatedTo(ChronoUnit.HOURS).plusHours(1);
            } else if (!minutes.get(t.getMinute())) {
                t = t.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
            } else if (!seconds.get(t.getSecond())) {
                t = t.plusSeconds(1);
            } else {
                ZonedDateTime candidate = ZonedDateTime.ofLocal(t, after.getZone(), after.getOffset());
                if (candidate.toInstant().isAfter(after.toInstant())) {
                    return Optional.of(candidate);
                }
                t = t.plusSeconds(1);
            }
        }
        return Optional.empty();
    }

    private boolean day(LocalDate date) {
        boolean byDay = lastDay ? date.getDayOfMonth() == date.lengthOfMonth() : days.get(date.getDayOfMonth());
        boolean byWeekday = weekdays.get(date.getDayOfWeek().getValue() % 7);
        if (anyDay && anyWeekday) {
            return true;
        }
        if (anyDay) {
            return byWeekday;
        }
        if (anyWeekday) {
            return byDay;
        }
        return byDay || byWeekday;
    }

    @Override
    public String toString() {
        return text;
    }

    private static BitSet field(String text, int min, int max, List<String> names, String what, boolean question) {
        BitSet out = new BitSet(max + 1);
        for (String item : text.split(",", -1)) {
            String range = item;
            int step = 1;
            int slash = item.indexOf('/');
            if (slash >= 0) {
                range = item.substring(0, slash);
                step = number(item.substring(slash + 1), 1, max, null, what + " step", text);
            }
            int from;
            int to;
            if (range.equals("*") || question && range.equals("?")) {
                from = min;
                to = max == 7 ? 6 : max;
            } else if (range.indexOf('-') > 0) {
                from = number(range.substring(0, range.indexOf('-')), min, max, names, what, text);
                to = number(range.substring(range.indexOf('-') + 1), min, max, names, what, text);
                if (to < from) {
                    throw new IllegalArgumentException("The " + what + " range " + range + " runs backwards. Write it low to high,"
                        + " such as " + to + "-" + from + ".");
                }
            } else {
                from = number(range, min, max, names, what, text);
                to = slash >= 0 ? (max == 7 ? 6 : max) : from;
            }
            for (int v = from; v <= to; v += step) {
                out.set(v);
            }
        }
        return out;
    }

    private static int number(String token, int min, int max, List<String> names, String what, String field) {
        if (names != null) {
            int named = names.indexOf(token.toUpperCase(Locale.ROOT));
            if (named >= 0) {
                return names == MONTHS ? named + 1 : named;
            }
        }
        try {
            int n = Integer.parseInt(token);
            if (n < min || n > max) {
                throw new IllegalArgumentException("The " + what + " " + n + " is outside " + min + "-" + max + ".");
            }
            return n;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("\"" + field + "\" isn't a valid " + what + " field: use *, a number, a range such as"
                + " 1-5, a list such as 1,15, a step such as */15" + (names == null ? "" : ", or names such as "
                + (names == MONTHS ? "JAN" : "MON")) + ".");
        }
    }
}
