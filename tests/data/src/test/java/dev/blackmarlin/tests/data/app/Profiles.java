package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.UUID;

@Repository
public interface Profiles extends CrudRepository<Profile, UUID> {
}
