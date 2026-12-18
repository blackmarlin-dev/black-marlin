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
    record Spec(boolean cron, String expression, String at, String zone) {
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
            String at = cron ? "" : stringValue(a, "at").strip();
            String zone = stringValue(a, "zone").strip();
            String label = (cron ? "@Cron" : "@Every") + " on " + where + ": ";
            if (!expression.contains("${") && !expression.equals("-")) {
                String problem = cron ? cronProblem(expression) : everyProblem(expression);
                if (problem == null && !at.isEmpty() && !wholeDays(expression)) {
                    problem = "a time of day (at = \"" + at + "\") needs an interval in whole days, such as 1d or 10d, not "
                        + expression + ".";
                }
                if (problem != null) {
                    fail.accept(m, label + problem);
                    return null;
                }
            }
            if (!at.isEmpty() && !at.matches("(?i)(\\d{1,2}:\\d{2}(:\\d{2})?|\\d{1,2}(:\\d{2})?\\s*(am|pm))")) {
                fail.accept(m, label + "\"" + at + "\" isn't a time of day. Use 10:00, 22:30, 10am or 6:30pm.");
                return null;
            }
            if (!zone.isEmpty()) {
                try {
                    java.time.ZoneId.of(zone);
                } catch (java.time.DateTimeException e) {
                    fail.accept(m, label + "zone \"" + zone + "\" isn't a time zone. Use a region such as Europe/Paris, or UTC.");
                    return null;
                }
            }
            specs.add(new Spec(cron, expression, at, zone));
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
            s.append("\n            ").append(spec.cron()
                ? ".cron(" + RepositoryGenerator.q(spec.expression()) + ", " + RepositoryGenerator.q(spec.zone()) + ")"
                : ".every(" + RepositoryGenerator.q(spec.expression()) + ", " + RepositoryGenerator.q(spec.at()) + ", "
                    + RepositoryGenerator.q(spec.zone()) + ")");
        }
        return s.append(";").toString();
    }

    private static boolean wholeDays(String interval) {
        String t = interval.toLowerCase(Locale.ROOT);
        if (t.matches("\\d+\\s*d")) {
            return true;
        }
        try {
            return java.time.Duration.parse(interval).toMillis() % 86_400_000L == 0;
        } catch (RuntimeException e) {
            return false;
        }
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

    /** What's wrong with an interval, or null. The scheduler parses it the same way at startup. */
    static String everyProblem(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        if (t.matches("\\d+\\s*(ms|s|m|h|d)")) {
            return t.matches("0+\\s*\\D+") || t.matches("[0-9]\\s*ms") ? "\"" + text + "\" is too short; the shortest interval is 10ms." : null;
        }
        try {
            java.time.Duration.parse(text);
            return null;
        } catch (RuntimeException e) {
            return "\"" + text + "\" isn't an interval. Use 500ms, 30s, 5m, 1h, 1d or ISO-8601 such as PT90S.";
        }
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

    private String stringValue(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                return String.valueOf(entry.getValue().getValue());
            }
        }
        return "";
    }
}
