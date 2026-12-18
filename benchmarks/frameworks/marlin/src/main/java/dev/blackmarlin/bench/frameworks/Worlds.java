package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;

@Repository
public interface Worlds extends CrudRepository<World, Integer> {
}
