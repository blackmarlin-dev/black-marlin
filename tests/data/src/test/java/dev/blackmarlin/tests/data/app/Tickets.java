package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.Repository;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface Tickets extends CrudRepository<Ticket, UUID> {

    List<Ticket> findByStateOrderByTitle(Ticket.State state);

    List<Ticket> findByStateInOrderByTitle(Collection<Ticket.State> states);

    long countByPriority(Ticket.Priority priority);

    @Query("state = :state and priority >= :priority order by title")
    List<Ticket> atLeast(Ticket.State state, Ticket.Priority priority);
}
