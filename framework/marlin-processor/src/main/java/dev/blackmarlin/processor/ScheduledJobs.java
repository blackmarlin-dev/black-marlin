package dev.blackmarlin.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;

/**
 * {@code @Cron} and {@code @Every} methods: their checks, and the line of wiring that registers
 * each with marlin-scheduler's {@code Jobs}.
 */
final class ScheduledJobs {

    static final String CRON = "dev.blackmarlin.scheduler.Cron";
    static final String EVERY = "dev.blackmarlin.scheduler.Every";
    static final String CRON_LIST = CRON + ".List";
    static final String EVERY_LIST = EVERY + ".List";
    private static final String CONTEXT = "dev.blackmarlin.scheduler.JobContext";
    private static final List<String> MONTHS = List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final List<String> DAYS = List.of("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT");
    private static final List<String> MACROS = List.of("@yearly", "@annually", "@monthly", "@weekly", "@daily", "@midnight", "@hourly");

    /** One schedule as written. */
    record Spec(boolean cron, String expression, List<String> on, List<String> at, String from, String zone) {
    }

    /** One job method, checked: it runs at each of its schedules. */
    record Method(ExecutableElement method, String name, boolean context, List<Spec> schedules) {
    }

    private final ProcessingEnvironment env;

    ScheduledJobs(ProcessingEnvironment env) {
        this.env = env;
    }

    static boolean annotated(Element element) {
        return annotation(element, CRON) != null || annotation(element, EVERY) != null
            || annotation(element, CRON_LIST) != null || annotation(element, EVERY_LIST) != null;
    }

    /** Checks one method; null after reporting what's wrong. */
    Method check(ExecutableElement m, TypeElement owner, BiConsumer<Element, String> fail) {
        String where = owner.getSimpleName() + "." + m.getSimpleName();
        List<AnnotationMirror> crons = all(m, CRON, CRON_LIST);
        List<AnnotationMirror> everys = all(m, EVERY, EVERY_LIST);
        String kind = crons.isEmpty() ? "@Every" : everys.isEmpty() ? "@Cron" : "@Cron/@Every";
        if (m.getModifiers().contains(Modifier.STATIC) || !m.getModifiers().contains(Modifier.PUBLIC)) {
            fail.accept(m, kind + " method " + where + " must be public and not static: the scheduler calls it on the provider"
                + " Black Marlin creates.");
            return null;
        }
        boolean context = false;
        if (m.getParameters().size() == 1 && m.getParameters().getFirst().asType().toString().equals(CONTEXT)) {
            context = true;
        } else if (!m.getParameters().isEmpty()) {
            fail.accept(m, where + " is a scheduled job, so it takes no parameters, or one JobContext. Inject what it needs into "
                + owner.getSimpleName() + "'s constructor.");
            return null;
        }
        String name = "";
        List<Spec> specs = new ArrayList<>();
        for (AnnotationMirror a : concat(crons, everys)) {
            boolean cron = crons.contains(a);
            String given = stringValue(a, "name");
            if (!given.isEmpty()) {
                if (!name.isEmpty() && !name.equals(given)) {
                    fail.accept(m, where + " is named both \"" + name + "\" and \"" + given + "\". It's one job: name it once.");
                    return null;
                }
                name = given;
            }
            String expression = stringValue(a, "value").strip();
            List<String> on = cron ? List.of() : stringValues(a, "on");
            List<String> at = cron ? List.of() : stringValues(a, "at");
            String from = cron ? "" : stringValue(a, "from").strip();
            String zone = stringValue(a, "zone").strip();
            String label = (cron ? "@Cron" : "@Every") + " on " + where + ": ";
            String problem = cron ? (literal(expression) ? cronProblem(expression) : null) : everyProblem(expression, on, at, from);
            if (problem != null) {
                fail.accept(m, label + problem);
                return null;
            }
            if (!zone.isEmpty()) {
                try {
                    java.time.ZoneId.of(zone);
                } catch (java.time.DateTimeException e) {
                    fail.accept(m, label + "zone \"" + zone + "\" isn't a time zone" + zoneFix(zone));
                    return null;
                }
            }
            specs.add(new Spec(cron, expression, on, at, from, zone));
        }
        return new Method(m, name.isEmpty() ? owner.getSimpleName() + "." + m.getSimpleName() : name, context, specs);
    }

    /** The wiring that registers {@code job} on provider {@code var}: the job, then one line per schedule. */
    static String line(String container, String var, TypeElement owner, Method job) {
        String call = var + "." + job.method().getSimpleName() + (job.context() ? "(jobContext)" : "()");
        StringBuilder s = new StringBuilder("        dev.blackmarlin.scheduler.Jobs.of(" + container + ").job("
            + RepositoryGenerator.q(job.name()) + ", jobContext -> " + call + ", "
            + RepositoryGenerator.q(owner.getSimpleName() + "#" + job.method().getSimpleName()) + ")");
        for (Spec spec : job.schedules()) {
            String q = RepositoryGenerator.q(spec.expression());
            s.append("\n            ");
            if (spec.cron()) {
                s.append(".cron(").append(q).append(", ").append(RepositoryGenerator.q(spec.zone())).append(")");
            } else if (spec.on().isEmpty() && spec.from().isEmpty() && spec.at().size() <= 1) {
                s.append(".every(").append(q).append(", ").append(RepositoryGenerator.q(spec.at().isEmpty() ? "" : spec.at().getFirst()))
                    .append(", ").append(RepositoryGenerator.q(spec.zone())).append(")");
            } else {
                s.append(".every(").append(q).append(", ").append(list(spec.on())).append(", ").append(list(spec.at())).append(", ")
                    .append(RepositoryGenerator.q(spec.from())).append(", ").append(RepositoryGenerator.q(spec.zone())).append(")");
            }
        }
        return s.append(";").toString();
    }

    private static String list(List<String> values) {
        return "java.util.List.of(" + String.join(", ", values.stream().map(RepositoryGenerator::q).toList()) + ")";
    }

    private static boolean literal(String value) {
        return !value.contains("${") && !value.equals("-");
    }

    /** The annotation and those inside its repeat container, in source order. */
    @SuppressWarnings("unchecked")
    private static List<AnnotationMirror> all(Element element, String single, String container) {
        List<AnnotationMirror> out = new ArrayList<>();
        AnnotationMirror one = annotation(element, single);
        if (one != null) {
            out.add(one);
        }
        AnnotationMirror many = annotation(element, container);
        if (many != null) {
            for (var entry : many.getElementValues().entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals("value")) {
                    for (AnnotationValue v : (List<? extends AnnotationValue>) entry.getValue().getValue()) {
                        out.add((AnnotationMirror) v.getValue());
                    }
                }
            }
        }
        return out;
    }

    private static List<AnnotationMirror> concat(List<AnnotationMirror> a, List<AnnotationMirror> b) {
        List<AnnotationMirror> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    // ---------------------------------------------------------------- syntax

    /** What an interval is: shorter than a day, whole days, or weeks, months or years ({@code unit}). */
    private record Interval(boolean subDay, String unit) {
    }

    /**
     * What's wrong with an {@code @Every}, or null. The scheduler reads the same forms at startup
     * (CalendarSpec), where values from configuration are checked.
     */
    static String everyProblem(String text, List<String> on, List<String> at, String from) {
        Interval interval = null;
        if (literal(text)) {
            Object read = interval(text.strip());
            if (read instanceof String problem) {
                return problem;
            }
            interval = (Interval) read;
        }
        List<String> times = new ArrayList<>();
        for (String time : at) {
            if (!literal(time)) {
                continue;
            }
            String normal = timeOfDay(time);
            if (normal == null) {
                return "\"" + time + "\" isn't a time of day. Use 10:00, 22:30, 10am or 6:30pm.";
            }
            if (times.contains(normal)) {
                return "at lists " + normal.substring(0, 5) + " twice. Keep one.";
            }
            times.add(normal);
        }
        if (literal(from) && !from.isEmpty()) {
            try {
                java.time.LocalDate.parse(from);
            } catch (java.time.format.DateTimeParseException e) {
                return "from = \"" + from + "\" isn't a date. Write it as 2027-02-01.";
            }
        }
        if (interval == null) {
            return null;
        }
        if (interval.subDay()) {
            if (!at.isEmpty()) {
                return "a time of day (at = \"" + String.join("\", \"", at) + "\") needs an interval of a day or more, such as 1d, 1w"
                    + " or 1mo, not " + text + ".";
            }
            if (!on.isEmpty()) {
                return "on = \"" + on.getFirst() + "\" needs an interval in weeks, months or years, such as 1w or 3mo, not " + text + ".";
            }
            return from.isEmpty() ? null : "from needs an interval of a day or more, such as 1d, 1w or 1mo, not " + text + ".";
        }
        if (interval.unit() == null) {
            return on.isEmpty() ? null
                : "on = \"" + on.getFirst() + "\" needs an interval in weeks, months or years, such as 1w or 3mo. For days, leave on"
                    + " out.";
        }
        for (String day : on) {
            if (literal(day)) {
                String problem = dayProblem(interval.unit(), day.strip());
                if (problem != null) {
                    return problem;
                }
            }
        }
        return null;
    }

    /** An {@link Interval}, or what's wrong as a String. */
    private static Object interval(String t) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*([A-Za-z]+)").matcher(t);
        if (m.matches()) {
            String word = m.group(2);
            if (word.equals("M")) {
                return "\"" + t + "\" could mean minutes or months. Write " + m.group(1) + "m for minutes or " + m.group(1)
                    + "mo for months.";
            }
            long n;
            try {
                n = Long.parseLong(m.group(1));
            } catch (NumberFormatException e) {
                return "\"" + t + "\" is too long an interval.";
            }
            String unit = switch (word.toLowerCase(Locale.ROOT)) {
                case "ms", "millis", "millisecond", "milliseconds" -> "ms";
                case "s", "sec", "secs", "second", "seconds", "m", "min", "mins", "minute", "minutes",
                     "h", "hr", "hrs", "hour", "hours" -> "short";
                case "d", "day", "days" -> "days";
                case "w", "wk", "week", "weeks" -> "weeks";
                case "mo", "month", "months" -> "months";
                case "y", "yr", "year", "years" -> "years";
                default -> null;
            };
            if (unit == null) {
                return wrongInterval(t);
            }
            if (n == 0) {
                return "\"" + t + "\" is no interval at all. Use 1 or more.";
            }
            if (unit.equals("ms") && n < 10) {
                return "\"" + t + "\" is too short; the shortest interval is 10ms.";
            }
            if (!unit.equals("ms") && !unit.equals("short") && n > 10_000) {
                return "\"" + t + "\" is too long an interval.";
            }
            return switch (unit) {
                case "ms", "short" -> new Interval(true, null);
                case "days" -> new Interval(false, null);
                default -> new Interval(false, unit);
            };
        }
        try {
            java.time.Duration d = java.time.Duration.parse(t);
            if (d.toMillis() < 10) {
                return "\"" + t + "\" is too short; the shortest interval is 10ms.";
            }
            return new Interval(d.toMillis() % 86_400_000L != 0, null);
        } catch (RuntimeException e) {
            return wrongInterval(t);
        }
    }

    private static String wrongInterval(String t) {
        return "\"" + t + "\" isn't an interval. Use 500ms, 30s, 5m, 1h, 1d, 2w, 3mo, 1y, words such as \"3 months\", or ISO-8601"
            + " such as PT90S.";
    }

    private static final List<String> NTH = List.of("last", "first", "second", "third", "fourth");

    /** What's wrong with one {@code on} value for {@code unit} (weeks, months or years), or null. */
    private static String dayProblem(String unit, String t) {
        String[] w = t.split("\\s+");
        switch (unit) {
            case "weeks" -> {
                return w.length == 1 && weekday(w[0]) ? null
                    : "on = \"" + t + "\" isn't a weekday. With weeks, name days: MON, TUE, WED, THU, FRI, SAT or SUN.";
            }
            case "months" -> {
                boolean ok = w.length == 1 && (w[0].equalsIgnoreCase("last")
                        || w[0].matches("\\d{1,2}") && Integer.parseInt(w[0]) >= 1 && Integer.parseInt(w[0]) <= 31)
                    || w.length == 2 && NTH.contains(w[0].toLowerCase(Locale.ROOT)) && weekday(w[1]);
                return ok ? null : "on = \"" + t + "\" isn't a day of the month. With months, write a day from 1 to 31, last, or a"
                    + " weekday such as first MON or last FRI (first to fourth, or last).";
            }
            default -> {
                if (w.length == 2) {
                    java.time.Month month = month(w[0]);
                    String day = w[1];
                    if (month == null) {
                        month = month(w[1]);
                        day = w[0];
                    }
                    if (month != null && day.matches("\\d{1,2}")) {
                        int d = Integer.parseInt(day);
                        return d >= 1 && d <= month.maxLength() ? null : "on = \"" + t + "\": "
                            + month.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH) + " has no day " + d + ".";
                    }
                }
                return "on = \"" + t + "\" isn't a date. With years, write a month and a day, such as MAR 15.";
            }
        }
    }

    private static boolean weekday(String word) {
        String w = word.toUpperCase(Locale.ROOT);
        for (java.time.DayOfWeek d : java.time.DayOfWeek.values()) {
            if (d.name().equals(w) || d.name().substring(0, 3).equals(w)) {
                return true;
            }
        }
        return false;
    }

    private static java.time.Month month(String word) {
        String w = word.toUpperCase(Locale.ROOT);
        for (java.time.Month m : java.time.Month.values()) {
            if (m.name().equals(w) || m.name().substring(0, 3).equals(w)) {
                return m;
            }
        }
        return null;
    }

    /** A time of day as HH:MM:SS, as the scheduler reads it, or null. */
    private static String timeOfDay(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,2})(?::(\\d{2}))?(?::(\\d{2}))?\\s*(am|pm)?")
            .matcher(text.strip().toLowerCase(Locale.ROOT));
        if (!m.matches() || m.group(2) == null && m.group(4) == null) {
            return null;
        }
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        int second = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
        if (m.group(4) != null) {
            if (hour < 1 || hour > 12) {
                return null;
            }
            hour = hour % 12 + (m.group(4).equals("pm") ? 12 : 0);
        }
        return hour > 23 || minute > 59 || second > 59 ? null : String.format(Locale.ROOT, "%02d:%02d:%02d", hour, minute, second);
    }

    /** What's wrong with a cron expression, or null. The scheduler parses it fully at startup. */
    static String cronProblem(String text) {
        if (text.startsWith("@")) {
            return MACROS.contains(text.toLowerCase(Locale.ROOT)) ? null
                : "\"" + text + "\" isn't a cron macro. Use @hourly, @daily, @weekly, @monthly or @yearly.";
        }
        String[] f = text.split("\\s+");
        if (f.length == 5) {
            f = ("0 " + text).split("\\s+");
        } else if (f.length != 6) {
            return "\"" + text + "\" has " + f.length + " fields. Use six (second minute hour day-of-month month day-of-week), such"
                + " as \"0 0 3 * * *\" for 03:00 every day, or Unix cron's five.";
        }
        String[][] specs = {{"second", "0", "59"}, {"minute", "0", "59"}, {"hour", "0", "23"}, {"day of month", "1", "31"},
            {"month", "1", "12"}, {"day of week", "0", "7"}};
        for (int i = 0; i < 6; i++) {
            if (i == 3 && f[i].equalsIgnoreCase("L")) {
                continue;
            }
            String problem = field(f[i], specs[i][0], Integer.parseInt(specs[i][1]), Integer.parseInt(specs[i][2]),
                i == 4 ? MONTHS : i == 5 ? DAYS : null, i == 3 || i == 5);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    private static String field(String text, String what, int min, int max, List<String> names, boolean question) {
        for (String item : text.split(",", -1)) {
            String range = item;
            int slash = item.indexOf('/');
            if (slash >= 0) {
                range = item.substring(0, slash);
                if (!item.substring(slash + 1).matches("[1-9]\\d*")) {
                    return "\"" + text + "\" has the step \"" + item.substring(slash + 1) + "\"; a " + what + " step is a positive number.";
                }
            }
            if (range.equals("*") || question && range.equals("?")) {
                continue;
            }
            String[] ends = range.indexOf('-') > 0 ? range.split("-", 2) : new String[] {range};
            int[] values = new int[ends.length];
            for (int i = 0; i < ends.length; i++) {
                Integer v = value(ends[i], names);
                if (v == null) {
                    return "\"" + text + "\" isn't a valid " + what + " field: use *, a number, a range such as 1-5, a list such as"
                        + " 1,15, a step such as */15" + (names == null ? "" : ", or names such as " + (names == MONTHS ? "JAN" : "MON")) + ".";
                }
                if (v < min || v > max) {
                    return "the " + what + " " + v + " is outside " + min + "-" + max + ".";
                }
                values[i] = v;
            }
            if (values.length == 2 && values[1] < values[0]) {
                return "the " + what + " range " + range + " runs backwards. Write it low to high.";
            }
        }
        return null;
    }

    private static Integer value(String token, List<String> names) {
        if (names != null) {
            int named = names.indexOf(token.toUpperCase(Locale.ROOT));
            if (named >= 0) {
                return names == MONTHS ? named + 1 : named;
            }
        }
        return token.matches("\\d{1,2}") ? Integer.valueOf(token) : null;
    }

    static AnnotationMirror annotation(Element element, String type) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(type)) {
                return mirror;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<String> stringValues(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                Object value = entry.getValue().getValue();
                if (value instanceof List<?> list) {
                    return ((List<? extends AnnotationValue>) list).stream().map(v -> String.valueOf(v.getValue()).strip())
                        .filter(v -> !v.isEmpty()).toList();
                }
                String one = String.valueOf(value).strip();
                return one.isEmpty() ? List.of() : List.of(one);
            }
        }
        return List.of();
    }

    private String stringValue(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                return String.valueOf(entry.getValue().getValue());
            }
        }
        return "";
    }

    /** ": write Africa/Lagos." for a city alone, else where to look. */
    static String zoneFix(String zone) {
        String city = "/" + zone.strip().replace(' ', '_').toLowerCase(java.util.Locale.ROOT);
        return java.time.ZoneId.getAvailableZoneIds().stream()
            .filter(id -> id.toLowerCase(java.util.Locale.ROOT).endsWith(city))
            .sorted()
            .findFirst()
            .map(id -> ": write " + id + ".")
            .orElse(". Use a region such as Europe/Paris, or UTC.");
    }
}
