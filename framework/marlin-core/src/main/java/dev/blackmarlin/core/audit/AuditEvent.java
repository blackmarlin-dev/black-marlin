package dev.blackmarlin.core.audit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Something security-relevant that happened, such as a sign-in, a denied request or a role
 * change. Events never carry passwords, tokens or keys.
 *
 * @param at        when it happened
 * @param action    what happened, such as {@code account.sign-in} or {@code access.denied}
 * @param outcome   whether it worked
 * @param actor     who did it: the signed-in caller's subject, or {@code null} when anonymous
 * @param target    what it was done to, such as an account id, or {@code null}
 * @param request   the request it happened in, such as {@code POST /auth/sign-in}, or {@code null}
 * @param requestId the request's id, or {@code null} outside a request
 * @param ip        the client address, or {@code null} outside a request
 * @param details   more about it, such as {@code reason=wrong-password}
 * @param traceId   the W3C trace id of the work it happened in (ADR 0076), or {@code null}; log
 *                  lines carry it already, so {@link #fields()} leaves it out
 */
public record AuditEvent(Instant at, String action, Outcome outcome, String actor, String target, String request,
                         String requestId, String ip, Map<String, String> details, String traceId) {

    /** An event without a trace id. */
    public AuditEvent(Instant at, String action, Outcome outcome, String actor, String target, String request,
                      String requestId, String ip, Map<String, String> details) {
        this(at, action, outcome, actor, target, request, requestId, ip, details, null);
    }

    /** Whether the action worked. */
    public enum Outcome {
        /** It was done. */
        SUCCESS,
        /** It was attempted and failed, such as a wrong password. */
        FAILURE,
        /** It was refused by a rule, such as a missing role or a rate limit. */
        DENIED;

        /** The outcome in lower case, as logs show it. */
        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public AuditEvent {
        details = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    /** The event as ordered fields, for structured logs: action, outcome, then the rest when set. */
    public List<Map.Entry<String, Object>> fields() {
        List<Map.Entry<String, Object>> out = new ArrayList<>();
        out.add(Map.entry("action", action));
        out.add(Map.entry("outcome", outcome.label()));
        if (actor != null) {
            out.add(Map.entry("actor", actor));
        }
        if (target != null) {
            out.add(Map.entry("target", target));
        }
        if (request != null) {
            out.add(Map.entry("request", request));
        }
        if (ip != null) {
            out.add(Map.entry("ip", ip));
        }
        details.forEach((k, v) -> out.add(Map.entry(k, v)));
        return out;
    }

    /** A short line, such as {@code account.sign-in failure}. */
    public String summary() {
        return action + " " + outcome.label();
    }

    /** {@code account.sign-in failure target=… ip=… reason=wrong-password}, for logging backends without fields. */
    @Override
    public String toString() {
        StringBuilder s = new StringBuilder(summary());
        for (Map.Entry<String, Object> field : fields().subList(2, fields().size())) {
            s.append(' ').append(field.getKey()).append('=').append(field.getValue());
        }
        return s.toString();
    }
}
