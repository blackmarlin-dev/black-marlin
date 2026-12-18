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

    /** Every {@code days} days at {@code at}, on the days whose number since 1970-01-01 is a multiple of {@code days}. */
    record DaysAtTrigger(long days, LocalTime at, ZoneId zone, String text) implements Trigger {
        @Override
        public Optional<Instant> next(Instant after) {
            ZonedDateTime from = after.atZone(zone);
            LocalDate day = from.toLocalDate();
            LocalDate first = day.minusDays(Math.floorMod(day.toEpochDay(), days));
            for (LocalDate d = first; ; d = d.plusDays(days)) {
                ZonedDateTime candidate = ZonedDateTime.ofLocal(d.atTime(at), zone, null);
                if (candidate.toInstant().isAfter(after)) {
                    return Optional.of(candidate.toInstant());
                }
            }
        }

        @Override
        public String describe() {
            return "every " + text + " at " + at + " (" + zone.getId() + ")";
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
