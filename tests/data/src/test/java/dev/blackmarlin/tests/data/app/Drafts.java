package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.SoftDeleteRepository;
import java.util.UUID;

@Repository
public interface Drafts extends SoftDeleteRepository<Draft, UUID> {
}
