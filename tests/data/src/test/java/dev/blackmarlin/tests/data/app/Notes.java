package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public interface Notes extends CrudRepository<Note, UUID> {

    List<Note> findByTitle(String title);

    @Query("title = :a or title = :b")
    List<Note> either(String a, String b);

    @Query("select * from notes where tenant_id = :tenant order by title")
    List<Note> mine();

    @Query(value = "select count(*) from notes", acrossTenants = true)
    long everywhere();
}
