package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.SoftDeleteRepository;
import java.util.List;
import java.util.UUID;

@Repository
public interface Memos extends SoftDeleteRepository<Memo, UUID> {

    List<Memo> findByBody(String body);

    long deleteByBody(String body);

    @Query("select id, body, created_by, updated_by, deleted_at from memos where deleted_at is not null order by body")
    List<Memo> trash();
}
