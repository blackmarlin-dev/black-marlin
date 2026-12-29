package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.audit.AuditLog;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.audit.AuditContext;
import java.util.Map;

@Authenticated
@Controller("/payments")
public class PaymentsController {

    private final Payments payments;
    private final AuditLog auditLog;

    public PaymentsController(Payments payments, AuditLog auditLog) {
        this.payments = payments;
        this.auditLog = auditLog;
    }

    @Post
    @Status(201)
    public Payment create(@Body Payment payment) {
        return payments.insert(payment);
    }

    /** A payment support enters for a customer: the reason, an entry of the app's own and an event (ADR 0092). */
    @Post("/support")
    @Status(201)
    public Payment createForCustomer(@Body Payment payment) {
        AuditContext.because("support ticket 4411");
        Payment created = payments.insert(payment);
        auditLog.record("payment.approved", "payments", created.id(), Map.of("limit", 500));
        Audit.success("payment.checked", created.id().toString(), Map.of("rule", "limits"));
        Audit.success("payment.viewed", created.id().toString(), Map.of());
        return created;
    }
}
