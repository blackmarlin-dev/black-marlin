package dev.blackmarlin.admin.app;

import dev.blackmarlin.admin.Admin;
import dev.blackmarlin.annotations.Roles;

/** Support and admins look tickets up by number or email. */
@Admin(entity = Ticket.class, list = {"number", "email", "status", "urgent", "total", "createdAt"},
       search = {"number", "email"})
@Roles({"admin", "support"})
public class TicketAdmin {
}
