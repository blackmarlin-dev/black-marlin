package dev.blackmarlin.core.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The reason for audit entries (ADR 0092), outside a request. */
class AuditContextTest {

    @Test
    void theReasonHoldsForTheWorkOnly() {
        assertEquals(Optional.empty(), AuditContext.reason());
        String inner = AuditContext.because("nightly import", () -> AuditContext.because("a retry",
            () -> AuditContext.reason().orElseThrow()));
        assertEquals("a retry", inner, "the innermost reason wins");
        AuditContext.because("clean-up", () -> assertEquals(Optional.of("clean-up"), AuditContext.reason()));
        assertEquals(Optional.empty(), AuditContext.reason());
    }

    @Test
    void outsideARequestTheWorkIsPassed() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> AuditContext.because("ticket 4411"));
        assertTrue(e.getMessage().endsWith("Outside a request, pass the work: AuditContext.because(reason, () -> ...)."),
            e.getMessage());
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
            () -> AuditContext.because(" ", () -> "x"));
        assertEquals("AuditContext.because needs a reason, such as \"support ticket 4411\".", blank.getMessage());
    }
}
