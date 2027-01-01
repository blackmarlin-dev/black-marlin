package dev.blackmarlin.admin.app;

import dev.blackmarlin.admin.Admin;
import dev.blackmarlin.annotations.Roles;

/** Only admins see refunds. */
@Admin(entity = Refund.class, label = "Refunds")
@Roles("admin")
public class RefundAdmin {
}
