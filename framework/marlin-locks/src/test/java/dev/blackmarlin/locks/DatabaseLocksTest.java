package dev.blackmarlin.locks;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.testcontainers.PostgresTestResource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** DatabaseLocks on Postgres in Docker, with the table from marlin_locks.sql. */
class DatabaseLocksTest extends LockStoreContract {

    private static Db db;

    @BeforeAll
    static void start() throws IOException {
        Map<String, String> postgres = new PostgresTestResource().start(Containers.config());
        db = Db.builder().url(postgres.get("db.url")).user(postgres.get("db.user")).password(postgres.get("db.password")).build();
        try (InputStream in = DatabaseLocks.class.getResourceAsStream("marlin_locks.sql")) {
            if (in == null) {
                throw new UncheckedIOException(new IOException("marlin_locks.sql is missing from the module"));
            }
            db.update("drop table if exists marlin_locks");
            db.update(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    @Override
    LockStore store() {
        return new DatabaseLocks(db);
    }
}
