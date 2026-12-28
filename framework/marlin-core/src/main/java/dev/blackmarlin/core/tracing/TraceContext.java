package dev.blackmarlin.core.tracing;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.RequestScope;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Where the current work sits in a W3C trace (ADR 0076): the trace it belongs to, this hop's span,
 * and the caller's {@code tracestate}. A request continues a valid incoming {@code traceparent}
 * or starts a trace; Kafka consumers, queue workers and gRPC services continue the one that came
 * with the message. marlin-client, Kafka, gRPC and the queue send it on.
 *
 * @param traceId    32 lowercase hex characters, shared by every hop of one action
 * @param spanId     16 lowercase hex characters, this hop's
 * @param parentId   the caller's span id, or {@code null} when this hop started the trace
 * @param flags      the trace flags, such as {@code 01} when the caller sampled it
 * @param traceState the caller's {@code tracestate}, passed on unchanged, or {@code null}
 */
public record TraceContext(String traceId, String spanId, String parentId, String flags, String traceState) {

    /** The header names, W3C Trace Context. */
    public static final String TRACEPARENT = "traceparent";
    public static final String TRACESTATE = "tracestate";
    /** Whether requests carry trace context; on by default. */
    public static final String ENABLED = "marlin.tracing.enabled";
    /** Whether responses carry {@code traceresponse} (Trace Context Level 2); off by default. */
    public static final String RESPONSE_HEADER = "marlin.tracing.response-header";

    private static final ScopedValue<TraceContext> CURRENT = ScopedValue.newInstance();
    private static final String ZERO_TRACE = "00000000000000000000000000000000";
    private static final String ZERO_SPAN = "0000000000000000";
    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.ISO_8859_1);
    /** Longer tracestate values are dropped rather than passed on (the spec's limit is 512 characters). */
    private static final int MAX_TRACESTATE = 512;

    /**
     * Continues a caller's trace: the same trace id and flags, a new span for this hop.
     *
     * @param traceparent the {@code traceparent} header, or {@code null}
     * @param tracestate  the {@code tracestate} header, or {@code null}
     * @return the context, or empty when {@code traceparent} is missing or invalid
     */
    public static Optional<TraceContext> continued(String traceparent, String tracestate) {
        if (traceparent == null) {
            return Optional.empty();
        }
        String value = traceparent.strip();
        // version-traceid-parentid-flags; versions after 00 may add fields after a dash.
        if (value.length() < 55 || (value.length() > 55 && value.charAt(55) != '-') || value.charAt(2) != '-'
            || value.charAt(35) != '-' || value.charAt(52) != '-') {
            return Optional.empty();
        }
        String version = value.substring(0, 2);
        String trace = value.substring(3, 35);
        String parent = value.substring(36, 52);
        String flags = value.substring(53, 55);
        if (!hex(version) || version.equals("ff") || (version.equals("00") && value.length() != 55) || !hex(trace)
            || trace.equals(ZERO_TRACE) || !hex(parent) || parent.equals(ZERO_SPAN) || !hex(flags)) {
            return Optional.empty();
        }
        String state = tracestate == null || tracestate.isBlank() || tracestate.length() > MAX_TRACESTATE
            ? null : tracestate.strip();
        return Optional.of(new TraceContext(trace, newSpanId(), parent, flags, state));
    }

    /** A new trace, started by this hop. Not sampled: phase 1 records no spans. */
    public static TraceContext start() {
        return new TraceContext(newTraceId(), newSpanId(), null, "00", null);
    }

    /** The caller's trace continued, or a new one: what a request, consumer or worker runs in. */
    public static TraceContext continuedOrStarted(String traceparent, String tracestate) {
        return continued(traceparent, tracestate).orElseGet(TraceContext::start);
    }

    /**
     * The context of the current work: a request's, or the one {@link #runIn} set, such as for
     * a Kafka consumer.
     *
     * @return the context, or empty outside traced work or with tracing off
     */
    public static Optional<TraceContext> current() {
        if (CURRENT.isBound()) {
            return Optional.of(CURRENT.get());
        }
        return RequestScope.find().map(Context::trace);
    }

    /**
     * Runs work in a trace, such as a consumer handling an event that carried one.
     *
     * @param trace the context, or {@code null} to run the work as it is
     * @param work  the work
     * @return what the work returns
     * @throws Exception what the work throws
     */
    public static <T> T runIn(TraceContext trace, Callable<T> work) throws Exception {
        if (trace == null) {
            return work.call();
        }
        return ScopedValue.where(CURRENT, trace).call(work::call);
    }

    /** The {@code traceparent} value sending this context on: this hop's span is the next one's parent. */
    public String traceparent() {
        return "00-" + traceId + "-" + spanId + "-" + flags;
    }

    /** The {@code traceresponse} value (Trace Context Level 2): this hop's trace and span. */
    public String traceresponse() {
        return traceparent();
    }

    private static boolean hex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String newTraceId() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long high;
        long low;
        do {
            high = random.nextLong();
            low = random.nextLong();
        } while (high == 0 && low == 0);
        byte[] out = new byte[32];
        hex(high, out, 0);
        hex(low, out, 16);
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    private static String newSpanId() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long id;
        do {
            id = random.nextLong();
        } while (id == 0);
        byte[] out = new byte[16];
        hex(id, out, 0);
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    /** Writes {@code value} as 16 lowercase hex digits at {@code at}, with no String in between. */
    private static void hex(long value, byte[] out, int at) {
        for (int i = at + 15; i >= at; i--) {
            out[i] = HEX[(int) (value & 0xF)];
            value >>>= 4;
        }
    }
}
