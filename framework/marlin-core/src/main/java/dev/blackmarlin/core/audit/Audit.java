package dev.blackmarlin.core.audit;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.RequestScope;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Records {@link AuditEvent}s: to the {@code dev.blackmarlin.audit} logger (successes at INFO,
 * failures and denials at WARNING) and to the app's {@link AuditSink} providers.
 *
 * <p>Call the static methods from anywhere; Marlin's own modules do for sign-ins, denied
 * requests, rate limits, role and key changes. Inside a request the event goes to that app's
 * sinks and carries the caller, the request and the client address. Outside a request it goes
 * to the most recently started app's sinks.
 *
 * <pre>{@code
 * Audit.success("order.refunded", order.id(), Map.of("amount", amount.toString()));
 * }</pre>
 *
 * <p>Never put passwords, tokens, keys or other secrets in the details.
 */
public final class Audit {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.audit");
    private static final System.Logger SELF = System.getLogger("dev.blackmarlin.core.audit");

    /** The request attribute holding the app's audit, set for each request by the HTTP pipeline. */
    public static final String ATTRIBUTE = "marlin.audit";

    private static final Audit LOG_ONLY = new Audit(List.of(), true, Clock.systemUTC());
    private static volatile Audit latest = LOG_ONLY;

    private final List<AuditSink> sinks;
    private final boolean log;
    private final Clock clock;

    /**
     * An audit that writes to the log, if {@code log}, and to {@code sinks}.
     *
     * @param sinks where events go besides the log
     * @param log   whether events are logged; turn it off when a sink keeps them instead
     * @param clock the time source
     */
    public Audit(List<AuditSink> sinks, boolean log, Clock clock) {
        this.sinks = List.copyOf(sinks);
        this.log = log;
        this.clock = clock;
    }

    /** An audit that only logs. */
    public static Audit logOnly() {
        return LOG_ONLY;
    }

    /**
     * Makes this the audit for events outside requests. MarlinApp calls it when it starts.
     *
     * @return this audit
     */
    public Audit install() {
        latest = this;
        return this;
    }

    /** The audit that receives events now: the current request's app, or the latest started. */
    public static Audit current() {
        return RequestScope.find().map(c -> c.<Audit>attribute(ATTRIBUTE)).orElse(latest);
    }

    public static void success(String action, String target, Map<String, ?> details) {
        current().record(action, AuditEvent.Outcome.SUCCESS, target, details);
    }

    public static void failure(String action, String target, Map<String, ?> details) {
        current().record(action, AuditEvent.Outcome.FAILURE, target, details);
    }

    public static void denied(String action, String target, Map<String, ?> details) {
        current().record(action, AuditEvent.Outcome.DENIED, target, details);
    }

    /**
     * Records an event, filling in the caller, request and address from the current request.
     *
     * @param action  what happened, as {@code area.verb}, such as {@code account.sign-in}
     * @param outcome whether it worked
     * @param target  what it was done to, or {@code null}
     * @param details more about it; values are turned into text, and {@code null} values are left out
     */
    public void record(String action, AuditEvent.Outcome outcome, String target, Map<String, ?> details) {
        Optional<Context> ctx = RequestScope.find();
        Map<String, String> text = new LinkedHashMap<>();
        if (details != null) {
            details.forEach((k, v) -> {
                if (v != null) {
                    text.put(k, String.valueOf(v));
                }
            });
        }
        Object subject = ctx.map(c -> c.<Object>attribute(Context.SUBJECT)).orElse(null);
        AuditEvent event = new AuditEvent(clock.instant(), action, outcome, subject == null ? null : subject.toString(), target,
            ctx.map(c -> c.method() == null ? null : c.method() + " " + c.path()).orElse(null),
            ctx.map(Context::requestId).orElse(null), ctx.map(Context::clientAddress).orElse(null), text,
            dev.blackmarlin.core.tracing.TraceContext.current().map(dev.blackmarlin.core.tracing.TraceContext::traceId)
                .orElse(null));
        record(event);
    }

    /** Sends a finished event to the log and the sinks. */
    public void record(AuditEvent event) {
        if (log) {
            System.Logger.Level level = event.outcome() == AuditEvent.Outcome.SUCCESS
                ? System.Logger.Level.INFO : System.Logger.Level.WARNING;
            if (LOG.isLoggable(level)) {
                LOG.log(level, (Object) event);
            }
        }
        for (AuditSink sink : sinks) {
            try {
                sink.record(event);
            } catch (RuntimeException e) {
                SELF.log(System.Logger.Level.ERROR, "Audit sink " + sink.getClass().getName() + " failed on "
                    + event.summary() + "; the event is still in the audit log if it's on", e);
            }
        }
    }
}
