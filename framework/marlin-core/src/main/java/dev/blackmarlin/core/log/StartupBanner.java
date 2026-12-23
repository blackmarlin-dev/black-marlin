package dev.blackmarlin.core.log;

import java.util.List;

/**
 * What the app prints once it's listening. Logged to the {@code dev.blackmarlin} logger as an
 * object, so marlin-logging can draw it with colour; other backends print {@link #toString()}.
 *
 * @param version     the Black Marlin version
 * @param app         the app's name from {@code app.name}, or {@code null}
 * @param readyMillis time from {@code Marlin.create} until the server was listening
 * @param rows        labelled lines such as {@code listening http://127.0.0.1:6275}
 */
public record StartupBanner(String version, String app, long readyMillis, List<Row> rows) {

    public StartupBanner {
        rows = List.copyOf(rows);
    }

    /**
     * One labelled line of the banner.
     *
     * @param label a short lower-case label, for example {@code docs}
     * @param parts the values, shown separated by dots; a value starting with {@code http} is a link
     */
    public record Row(String label, List<String> parts) {

        public Row {
            parts = List.copyOf(parts);
        }

        public static Row of(String label, String... parts) {
            return new Row(label, List.of(parts));
        }
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("\n  Black Marlin ").append(version);
        if (app != null) {
            out.append(" - ").append(app);
        }
        out.append(" - ready in ").append(readyMillis).append(" ms\n\n");
        int width = rows.stream().mapToInt(r -> r.label().length()).max().orElse(0);
        for (Row row : rows) {
            out.append("    ").append(row.label()).append(" ".repeat(width - row.label().length() + 2))
                .append(String.join(", ", row.parts())).append('\n');
        }
        return out.toString();
    }
}
