package dev.blackmarlin.core.audit;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.RequestScope;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Why the current work is being done, for the audit entries it writes (ADR 0092). Every entry in
 * {@code marlin_audit_log} written after it, by a generated repository or by
 * {@code auditLog.record}, carries the reason.
 *
 * <pre>{@code
 * AuditContext.because("support ticket 4411");
 * orders.update(order.withStatus(Status.REFUNDED));
 * }</pre>
 *
 * <p>Inside a request the reason holds for the rest of it. Outside one, such as in a job, pass
 * the work: {@code AuditContext.because("nightly clean-up", () -> drafts.deleteOlderThan(cutoff))}.
 */
public final class AuditContext {

    /** The request attribute holding the reason. */
    public static final String ATTRIBUTE = "marlin.audit.reason";

    private static final ScopedValue<String> REASON = ScopedValue.newInstance();

    private AuditContext() {
    }

    /**
     * Sets the reason for the rest of the current request.
     *
     * @param reason why, such as {@code support ticket 4411}
     * @throws IllegalStateException outside a request
     */
    public static void because(String reason) {
        Context request = RequestScope.find().orElseThrow(() -> new IllegalStateException(
            "AuditContext.because(reason) sets the reason for the rest of a request, and there's no request here."
                + " Outside a request, pass the work: AuditContext.because(reason, () -> ...)."));
        request.attribute(ATTRIBUTE, checked(reason));
    }

    /**
     * Runs {@code work} with this reason on the entries it writes, inside a request or outside one.
     *
     * @return what the work returns
     */
    public static <T> T because(String reason, Supplier<T> work) {
        return ScopedValue.where(REASON, checked(reason)).call(work::get);
    }

    /** Runs {@code work} with this reason on the entries it writes, inside a request or outside one. */
    public static void because(String reason, Runnable work) {
        ScopedValue.where(REASON, checked(reason)).run(work);
    }

    /** The reason for the current work: the innermost {@code because(reason, work)}, else the request's. */
    public static Optional<String> reason() {
        if (REASON.isBound()) {
            return Optional.of(REASON.get());
        }
        return RequestScope.find().map(c -> c.<String>attribute(ATTRIBUTE));
    }

    private static String checked(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("AuditContext.because needs a reason, such as \"support ticket 4411\".");
        }
        return reason;
    }
}
