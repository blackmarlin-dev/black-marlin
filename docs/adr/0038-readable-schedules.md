# 0038. Readable schedules: weeks, months and years in `@Every`, and `Repeat` constants

**Status:** accepted; built · **Date:** 2026-12-20 · **Builds on:** [0019](0019-scheduler-from-annotations-with-optional-locks.md)

## Context
`@Every` takes intervals up to days: `30s`, `5m`, `10d`, with `at` for a time of day. Anything
tied to the calendar needs `@Cron`: "every Monday at 9", "the 1st of every month",
"quarterly on the last day", "every 15 March". Cron is compact, but few people read
`0 0 18 L 1,4,7,10 *` as "quarterly, last day, 18:00" at a glance. A field in the wrong position
still builds, as long as each value is in its range.

People ask for schedules in words: every three months, every year on a date, every other week
on Monday, the last Friday of the month. Annotation values must be compile-time constants, so
chained calls (`every(3).months().on(LAST)`) and calls with arguments in enums
(`EVERY_SECOND(3)`) can't be written in an annotation.

Days are already counted from 1970-01-01 in the zone, so every instance agrees on which days a
`10d` job runs without talking to the others. Weeks, months and years need the same property.

## Decision
- **New units in `@Every`:** `w` (weeks), `mo` (months) and `y` (years), next to `ms`, `s`, `m`,
  `h` and `d`. Each also has a word form: `"3 months"`, `"1 year"`, `"2 weeks"`, `"90 seconds"`.
  `M` is refused at build time: `1M` could mean a minute or a month, so the error says to write
  `1m` or `1mo`.
- **`on` says which day:**
  - with weeks, weekday names: `on = "MON"`, or several, `on = {"MON", "THU"}`;
  - with months, days of the month: `on = "1"`, `on = {"1", "15"}`, `on = "last"`, or a weekday
    in the month: `on = "first MON"`, `on = "last FRI"` (`first` to `fourth`, and `last`);
  - with years, a date: `on = "MAR 15"` (or `"15 MAR"`).
  A day the month doesn't have runs on the month's last day: `on = "31"` runs on 30 April and on
  28 or 29 February. A yearly `"FEB 29"` runs on 28 February in other years.
  Without `on`: Monday for weeks, the 1st for months, 1 January for years.
- **`at` takes several times:** `at = {"09:00", "18:30"}` runs at both. `at = "10:00"` still
  compiles, as Java accepts a single value for an array. Without `at`, calendar schedules run at
  00:00 in the zone. "Just before midnight" is written as a time: `at = "23:59"`.
- **Every instance agrees on the cycle.** Weeks count from Monday 29 December 1969, months from
  January 1970, years from 1970, all in the zone. So `3mo` runs in January, April, July and
  October; `6mo` in January and July; `2w` in alternate weeks. `from = "2027-02-01"` moves the
  cycle to start on that date, for "every other Monday, starting next Monday" or "every three
  months from February".
- **`Repeat` constants** for the common cases, in a final class of `String` constants, not an
  enum. They're compile-time constants, so they work as annotation values and combine with
  `on`, `at` and `zone`:
  ```java
  @Every(Repeat.HOURLY)
  @Every(value = Repeat.DAILY, at = "06:00")
  @Every(value = Repeat.WEEKLY, on = "MON", at = "09:00")
  @Every(value = Repeat.MONTHLY, on = "last", at = "18:00")
  @Every(value = Repeat.QUARTERLY, on = "first MON", at = "10:00", zone = "Africa/Lagos")
  @Every(value = Repeat.YEARLY, on = "MAR 15")
  ```
  `EVERY_MINUTE` (`1m`), `HOURLY` (`1h`), `DAILY` (`1d`), `WEEKLY` (`1w`), `FORTNIGHTLY` (`2w`),
  `MONTHLY` (`1mo`), `QUARTERLY` (`3mo`), `TWICE_A_YEAR` (`6mo`), `YEARLY` (`1y`).
- **Build checks**, each naming the fix:
  - `on` with an interval shorter than a week (`on` has no meaning for `5m`);
  - an `on` value that doesn't fit the unit: a weekday name with months, `"32"`, `"fifth MON"`,
    `"FEB 30"`;
  - `at` with an interval shorter than a day (as today), and a time listed twice;
  - `from` that isn't an ISO date, or `from` without a calendar unit;
  - the `M` unit.
  Values from configuration (`${...}`) are checked the same way at startup, as today.
- **Running.** A new `CalendarTrigger` computes the next run from the unit, count, `on` days,
  `at` times, zone and cycle start. Clock changes behave as for `at` today: a time skipped when
  clocks go forward runs at the first moment after the gap, and a time that happens twice runs
  once, at the first.
- **Seeing it.** The Dev UI's Jobs section and the logs describe schedules in words:
  "every 3 months on the last day at 18:00 (Africa/Lagos)". The Jobs section also shows the next
  three runs, so a schedule can be checked by eye. The guide gets a table of common schedules
  written both ways (`@Every` and `@Cron`).
- **`@Cron` stays** for anything else, such as weekdays 08:00–18:00 every 15 minutes. Stacking
  `@Cron` and `@Every` on one method still makes one job that runs at each.

## Consequences
- Most calendar schedules can be written without cron, and mistakes like a weekday in a monthly
  `on`, or `1M`, fail the build with the fix.
- The `at` attribute changes from `String` to `String[]`. Source written as `at = "10:00"` still
  compiles. Code that reads `@Every.at()` by reflection would see an array, but Marlin reads it
  only in the processor, which handles both.
- Monthly cycles count from January 1970 in the zone, like days. A team that wants "every three
  months from when we launched" sets `from`.
- Missed runs while the app is down are still not made up (ADR 0019).

## Not doing
- Chained calls or enums with arguments in annotations: Java doesn't allow them.
- Natural language parsing ("every second Tuesday after payday"): the forms above cover what
  people asked for, and each can be checked at build time.
- Business days and holiday calendars: those need data per country, and can come later as
  `on = "last business day"` with a calendar provider.

## Phases
One step: `@Every` units, `on`, `at` lists, `from`, `Repeat`, the processor checks with a
failing-build test each, `CalendarTrigger` with tests across month ends, leap years and clock
changes, the Dev UI's words and next runs, the guide.

## As built
- `CalendarSpec` reads intervals and `on` values; the processor runs the same rules, so a value
  from configuration fails at startup with the message the build would have given.
- `CalendarTrigger` replaces the old trigger for `at`. It handles days too: `@Every(value = "10d",
  at = "10:00")` and `from` with a day interval use it, while `10d` with neither still runs as a
  plain fixed interval.
- `from` works with day intervals as well as weeks, months and years ("every 10 days from
  2027-01-11"); with an interval under a day it fails, as planned.
- The Dev UI shows the next three runs in the browser's local time below the schedule in words;
  `/_marlin/api/jobs` returns them as `upcoming`.
- Counts above 10,000 are refused (`20000d` is a mistake, not a schedule), as is anything under
  10ms.
