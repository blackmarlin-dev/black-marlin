package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import dev.blackmarlin.tests.data.app.shared.RunState;
import java.util.List;
import java.util.UUID;

@Repository
public interface Runs extends CrudRepository<Run, UUID> {

    List<Run> findByStateIn(List<RunState> states);
}
