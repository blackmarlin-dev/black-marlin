package dev.blackmarlin.ops;

import dev.blackmarlin.core.metrics.MetricFamily;
import dev.blackmarlin.core.metrics.Timer;
import java.util.List;
import java.util.Map;

/** Writes metrics in the Prometheus text format, version 0.0.4. */
public final class PrometheusText {

    /** The response's content type. */
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private PrometheusText() {
    }

    /**
     * The metrics as Prometheus text.
     *
     * @param families what {@code Metrics.collect()} returned
     * @return one block per metric
     */
    public static String write(List<MetricFamily> families) {
        StringBuilder out = new StringBuilder(4096);
        for (MetricFamily f : families) {
            String base = f.name().replace('.', '_');
            String name = switch (f.type()) {
                case COUNTER -> base + "_total";
                case GAUGE -> f.unit().isEmpty() || base.endsWith("_" + f.unit()) ? base : base + "_" + f.unit();
                case TIMER -> base + "_seconds";
            };
            out.append("# HELP ").append(name).append(' ').append(help(f.description())).append('\n');
            out.append("# TYPE ").append(name).append(' ').append(switch (f.type()) {
                case COUNTER -> "counter";
                case GAUGE -> "gauge";
                case TIMER -> "histogram";
            }).append('\n');
            for (MetricFamily.Series s : f.series()) {
                if (f.type() == MetricFamily.Type.TIMER) {
                    timer(out, name, s.tags(), s.timer());
                } else {
                    out.append(name);
                    labels(out, s.tags(), null);
                    out.append(' ').append(number(s.value())).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static void timer(StringBuilder out, String name, Map<String, String> tags, Timer.Snapshot t) {
        long[] buckets = t.buckets();
        long cumulative = 0;
        for (int i = 0; i < Timer.BOUNDS.length; i++) {
            cumulative += buckets[i];
            out.append(name).append("_bucket");
            labels(out, tags, number(Timer.BOUNDS[i]));
            out.append(' ').append(cumulative).append('\n');
        }
        out.append(name).append("_bucket");
        labels(out, tags, "+Inf");
        out.append(' ').append(t.count()).append('\n');
        out.append(name).append("_sum");
        labels(out, tags, null);
        out.append(' ').append(number(t.sumSeconds())).append('\n');
        out.append(name).append("_count");
        labels(out, tags, null);
        out.append(' ').append(t.count()).append('\n');
    }

    private static void labels(StringBuilder out, Map<String, String> tags, String le) {
        if (tags.isEmpty() && le == null) {
            return;
        }
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append(tag.getKey()).append("=\"").append(escape(tag.getValue())).append('"');
        }
        if (le != null) {
            out.append(first ? "" : ",").append("le=\"").append(le).append('"');
        }
        out.append('}');
    }

    static String number(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String help(String text) {
        return text.replace("\\", "\\\\").replace("\n", "\\n");
    }
}
