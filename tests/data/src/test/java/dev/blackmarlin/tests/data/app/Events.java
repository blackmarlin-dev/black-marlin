package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.List;

@Repository
public interface Events extends CrudRepository<Event, Long> {

    List<Event> findByNameStartingWith(String prefix);

    int countByWeightGreaterThanEqual(int weight);
}
