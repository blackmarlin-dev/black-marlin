package dev.blackmarlin.scheduler;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.Month;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How {@link Every}'s value and {@code on} days read (ADR 0038). The processor checks the same
 * forms at build time; this reads them at startup, where values from configuration arrive.
 */
final class CalendarSpec {

    private static final Pattern AMOUNT = Pattern.compile("(\\d+)\\s*([A-Za-z]+)");

    private CalendarSpec() {
    }

    /** The calendar units: counted in the zone, so their length changes with months and clocks. */
    enum Unit {
        DAYS("day"), WEEKS("week"), MONTHS("month"), YEARS("year");

        final String word;

        Unit(String word) {
            this.word = word;
        }
    }

    /** An interval: a fixed length, or a number of calendar units. */
    record Interval(Duration fixed, Unit unit, int count) {

        /** A whole number of days, from {@code 10d} or ISO-8601 such as {@code P2D}. */
        boolean wholeDays() {
            return unit == Unit.DAYS || fixed != null && fixed.toMillis() % Duration.ofDays(1).toMillis() == 0;
        }

        /** Weeks, months or years: the units {@code on} applies to. */
        boolean calendar() {
            return unit != null && unit != Unit.DAYS;
        }
    }

    /** Reads an interval, or throws with what to write instead. */
    static Interval interval(String text) {
        String t = text.strip();
        Matcher m = AMOUNT.matcher(t);
        if (m.matches()) {
            String word = m.group(2);
            if (word.equals("M")) {
                throw new IllegalArgumentException("\"" + t + "\" could mean minutes or months. Write " + m.group(1) + "m for minutes or "
                    + m.group(1) + "mo for months.");
            }
            long n;
            try {
                n = Long.parseLong(m.group(1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("\"" + t + "\" is too long an interval.");
            }
            Interval interval = switch (word.toLowerCase(Locale.ROOT)) {
                case "ms", "millis", "millisecond", "milliseconds" -> fixed(Duration.ofMillis(n));
                case "s", "sec", "secs", "second", "seconds" -> fixed(Duration.ofSeconds(n));
                case "m", "min", "mins", "minute", "minutes" -> fixed(Duration.ofMinutes(n));
                case "h", "hr", "hrs", "hour", "hours" -> fixed(Duration.ofHours(n));
                case "d", "day", "days" -> new Interval(Duration.ofDays(n), Unit.DAYS, count(n, t));
                case "w", "wk", "week", "weeks" -> new Interval(null, Unit.WEEKS, count(n, t));
                case "mo", "month", "months" -> new Interval(null, Unit.MONTHS, count(n, t));
                case "y", "yr", "year", "years" -> new Interval(null, Unit.YEARS, count(n, t));
                default -> null;
            };
            if (interval == null) {
                throw new IllegalArgumentException(wrong(t));
            }
            if (n == 0) {
                throw new IllegalArgumentException("\"" + t + "\" is no interval at all. Use 1 or more.");
            }
            return check(interval, t);
        }
        try {
            return check(fixed(Duration.parse(t)), t);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException(wrong(t), e);
        }
    }

    private static Interval fixed(Duration d) {
        return new Interval(d, null, 0);
    }

    private static int count(long n, String text) {
        if (n > 10_000) {
            throw new IllegalArgumentException("\"" + text + "\" is too long an interval.");
        }
        return (int) n;
    }

    private static Interval check(Interval interval, String text) {
        if (interval.fixed() != null && interval.fixed().toMillis() < 10) {
            throw new IllegalArgumentException("\"" + text + "\" is too short; the shortest interval is 10ms.");
        }
        return interval;
    }

    private static String wrong(String text) {
        return "\"" + text + "\" isn't an interval. Use 500ms, 30s, 5m, 1h, 1d, 2w, 3mo, 1y, words such as \"3 months\", or"
            + " ISO-8601 such as PT90S.";
    }

    // ------------------------------------------------------------------ on

    /** One {@code on} value. */
    sealed interface Day {
        /** The dates it picks in the week, month or year that starts on {@code start}. */
        Optional<LocalDate> in(Unit unit, LocalDate start);

        String words();
    }

    record Weekday(DayOfWeek day) implements Day {
        @Override
        public Optional<LocalDate> in(Unit unit, LocalDate monday) {
            return Optional.of(monday.plusDays(day.getValue() - 1L));
        }

        @Override
        public String words() {
            return name(day);
        }
    }

    /** A day of the month, or the last one ({@code day} 0); past the month's end it's the last day. */
    record DayOfMonth(int day) implements Day {
        @Override
        public Optional<LocalDate> in(Unit unit, LocalDate first) {
            YearMonth month = YearMonth.from(first);
            return Optional.of(month.atDay(day == 0 ? month.lengthOfMonth() : Math.min(day, month.lengthOfMonth())));
        }

        @Override
        public String words() {
            return day == 0 ? "the last day" : "the " + ordinal(day);
        }
    }

    /** The first to fourth, or the last ({@code nth} 0), weekday of the month. */
    record NthWeekday(int nth, DayOfWeek day) implements Day {
        @Override
        public Optional<LocalDate> in(Unit unit, LocalDate first) {
            YearMonth month = YearMonth.from(first);
            if (nth == 0) {
                LocalDate last = month.atEndOfMonth();
                return Optional.of(last.minusDays(Math.floorMod(last.getDayOfWeek().getValue() - day.getValue(), 7)));
            }
            LocalDate firstOne = first.plusDays(Math.floorMod(day.getValue() - first.getDayOfWeek().getValue(), 7));
            return Optional.of(firstOne.plusWeeks(nth - 1L));
        }

        @Override
        public String words() {
            return "the " + List.of("last", "first", "second", "third", "fourth").get(nth) + " " + name(day);
        }
    }

    /** A date in the year; 29 February is the 28th in other years. */
    record Date(Month month, int day) implements Day {
        @Override
        public Optional<LocalDate> in(Unit unit, LocalDate january) {
            YearMonth ym = YearMonth.of(january.getYear(), month);
            return Optional.of(ym.atDay(Math.min(day, ym.lengthOfMonth())));
        }

        @Override
        public String words() {
            return day + " " + month.getDisplayName(TextStyle.FULL, Locale.ENGLISH);
        }
    }

    /** What {@code on} means when it's empty. */
    static Day firstDay(Unit unit) {
        return switch (unit) {
            case WEEKS -> new Weekday(DayOfWeek.MONDAY);
            case MONTHS -> new DayOfMonth(1);
            case YEARS -> new Date(Month.JANUARY, 1);
            case DAYS -> throw new IllegalArgumentException("days have no on");
        };
    }

    /** Reads one {@code on} value for {@code unit}, or throws with what to write instead. */
    static Day day(Unit unit, String text) {
        String t = text.strip();
        String[] words = t.split("\\s+");
        switch (unit) {
            case WEEKS -> {
                DayOfWeek day = words.length == 1 ? weekday(words[0]) : null;
                if (day == null) {
                    throw new IllegalArgumentException("on = \"" + t + "\" isn't a weekday. With weeks, name days: MON, TUE, WED, THU,"
                        + " FRI, SAT or SUN.");
                }
                return new Weekday(day);
            }
            case MONTHS -> {
                if (words.length == 1 && words[0].equalsIgnoreCase("last")) {
                    return new DayOfMonth(0);
                }
                if (words.length == 1 && words[0].matches("\\d{1,2}")) {
                    int day = Integer.parseInt(words[0]);
                    if (day >= 1 && day <= 31) {
                        return new DayOfMonth(day);
                    }
                }
                if (words.length == 2) {
                    int nth = List.of("last", "first", "second", "third", "fourth").indexOf(words[0].toLowerCase(Locale.ROOT));
                    DayOfWeek day = weekday(words[1]);
                    if (nth >= 0 && day != null) {
                        return new NthWeekday(nth, day);
                    }
                }
                throw new IllegalArgumentException("on = \"" + t + "\" isn't a day of the month. With months, write a day from 1"
                    + " to 31, last, or a weekday such as first MON or last FRI (first to fourth, or last).");
            }
            case YEARS -> {
                if (words.length == 2) {
                    Month month = month(words[0]);
                    String day = words[1];
                    if (month == null) {
                        month = month(words[1]);
                        day = words[0];
                    }
                    if (month != null && day.matches("\\d{1,2}")) {
                        int d = Integer.parseInt(day);
                        if (d >= 1 && d <= month.maxLength()) {
                            return new Date(month, d);
                        }
                        throw new IllegalArgumentException("on = \"" + t + "\": " + month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
                            + " has no day " + d + ".");
                    }
                }
                throw new IllegalArgumentException("on = \"" + t + "\" isn't a date. With years, write a month and a day, such as"
                    + " MAR 15.");
            }
            default -> throw new IllegalArgumentException("on = \"" + t + "\" needs an interval in weeks, months or years, such as"
                + " 1w, 3mo or 1y.");
        }
    }

    private static DayOfWeek weekday(String word) {
        String w = word.toUpperCase(Locale.ROOT);
        for (DayOfWeek d : DayOfWeek.values()) {
            if (d.name().equals(w) || d.name().substring(0, 3).equals(w)) {
                return d;
            }
        }
        return null;
    }

    private static Month month(String word) {
        String w = word.toUpperCase(Locale.ROOT);
        for (Month m : Month.values()) {
            if (m.name().equals(w) || m.name().substring(0, 3).equals(w)) {
                return m;
            }
        }
        return null;
    }

    static String name(DayOfWeek day) {
        return day.getDisplayName(TextStyle.FULL, Locale.ENGLISH);
    }

    private static String ordinal(int n) {
        String suffix = n % 100 >= 11 && n % 100 <= 13 ? "th" : switch (n % 10) {
            case 1 -> "st";
            case 2 -> "nd";
            case 3 -> "rd";
            default -> "th";
        };
        return n + suffix;
    }
}
