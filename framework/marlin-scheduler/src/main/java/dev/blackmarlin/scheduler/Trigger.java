package dev.blackmarlin.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

/** When a job runs next. */
sealed interface Trigger {

    /** The first run strictly after {@code after}, or empty when there's none. */
    Optional<Instant> next(Instant after);

    /** For the Dev UI, such as {@code 0 0 3 * * * (UTC)} or {@code every 5m}. */
    String describe();

    record CronTrigger(CronExpression cron, ZoneId zone) implements Trigger {
        @Override
        public Optional<Instant> next(Instant after) {
            return cron.next(after.atZone(zone)).map(ZonedDateTime::toInstant);
        }

        @Override
        public String describe() {
            return cron + " (" + zone.getId() + ")";
        }
    }

    record EveryTrigger(Duration interval, String text) implements Trigger {
        @Override
        public Optional<Instant> next(Instant after) {
            long period = interval.toMillis();
            return Optional.of(Instant.ofEpochMilli((Math.floorDiv(after.toEpochMilli(), period) + 1) * period));
        }

        @Override
        public String describe() {
            return "every " + text;
        }
    }

    /**
     * Every {@code count} days, weeks, months or years, on the {@code on} days, at each of the
     * {@code at} times. Periods are numbered from 1970 in the zone (weeks from Monday
     * 29 December 1969), and the job runs in those whose number is a multiple of {@code count},
     * counted from {@code from}'s period when it's set, so every instance agrees on them. Nothing
     * runs before {@code from}.
     */
    record CalendarTrigger(CalendarSpec.Unit unit, int count, List<CalendarSpec.Day> on, List<LocalTime> at, ZoneId zone,
                           LocalDate from) implements Trigger {

        public CalendarTrigger {
            on = List.copyOf(on);
            at = List.copyOf(at).stream().sorted().toList();
        }

        @Override
        public Optional<Instant> next(Instant after) {
            long period = period(after.atZone(zone).toLocalDate());
            long phase = from == null ? 0 : Math.floorMod(period(from), count);
            long first = period - Math.floorMod(period - phase, count);
            if (from != null) {
                first = Math.max(first, period(from));
            }
            // Every period holds at least one run, so the second one checked always has one after `after`.
            for (long p = first; p <= first + 2L * count; p += count) {
                Instant best = null;
                for (LocalDate date : dates(p)) {
                    if (from != null && date.isBefore(from)) {
                        continue;
                    }
                    for (LocalTime time : at) {
                        Instant run = ZonedDateTime.ofLocal(date.atTime(time), zone, null).toInstant();
                        if (run.isAfter(after) && (best == null || run.isBefore(best))) {
                            best = run;
                        }
                    }
                }
                if (best != null) {
                    return Optional.of(best);
                }
            }
            return Optional.empty();
        }

        private long period(LocalDate date) {
            return switch (unit) {
                case DAYS -> date.toEpochDay();
                case WEEKS -> Math.floorDiv(date.toEpochDay() + 3, 7);
                case MONTHS -> (date.getYear() - 1970L) * 12 + date.getMonthValue() - 1;
                case YEARS -> date.getYear() - 1970L;
            };
        }

        private List<LocalDate> dates(long period) {
            if (unit == CalendarSpec.Unit.DAYS) {
                return List.of(LocalDate.ofEpochDay(period));
            }
            LocalDate start = switch (unit) {
                case WEEKS -> LocalDate.ofEpochDay(period * 7 - 3);
                case MONTHS -> LocalDate.of(1970, 1, 1).plusMonths(period);
                default -> LocalDate.of(1970 + (int) period, 1, 1);
            };
            List<CalendarSpec.Day> days = on.isEmpty() ? List.of(CalendarSpec.firstDay(unit)) : on;
            return days.stream().map(d -> d.in(unit, start)).flatMap(Optional::stream).distinct().toList();
        }

        @Override
        public String describe() {
            StringBuilder s = new StringBuilder("every ");
            s.append(count == 1 ? unit.word : count + " " + unit.word + "s");
            if (!on.isEmpty()) {
                s.append(" on ").append(and(on.stream().map(CalendarSpec.Day::words).toList()));
            }
            s.append(" at ").append(and(at.stream().map(LocalTime::toString).toList()));
            if (from != null) {
                s.append(", from ").append(from);
            }
            return s.append(" (").append(zone.getId()).append(")").toString();
        }

        private static String and(List<String> items) {
            return items.size() == 1 ? items.getFirst()
                : String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.getLast();
        }
    }

    /** Each of several schedules: whichever comes first. */
    record AnyTrigger(List<Trigger> triggers) implements Trigger {
        @Override
        public Optional<Instant> next(Instant after) {
            return triggers.stream().map(t -> t.next(after)).flatMap(Optional::stream).min(Instant::compareTo);
        }

        @Override
        public String describe() {
            return String.join(" and ", triggers.stream().map(Trigger::describe).toList());
        }
    }
}
