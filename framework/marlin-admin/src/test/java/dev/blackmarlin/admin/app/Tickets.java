package dev.blackmarlin.admin.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.UUID;

@Repository
public interface Tickets extends CrudRepository<Ticket, UUID> {
}
