package dev.blackmarlin.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.queue.QueueStore.State;
import dev.blackmarlin.testcontainers.PostgresTestResource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The contract on Postgres in Docker, plus what only this store does: joining transactions. */
class DatabaseQueueStoreTest extends QueueStoreContract {

    static Db db;

    @BeforeAll
    static void postgres() throws Exception {
        Map<String, String> settings = new PostgresTestResource().start(
            Config.load(Path.of("build/no-config"), new String[0], Map.of(), DatabaseQueueStoreTest.class.getClassLoader()));
        db = Db.builder().url(settings.get("db.url")).user(settings.get("db.user")).password(settings.get("db.password")).build();
        String schema = new String(DatabaseQueueStoreTest.class.getResourceAsStream("/dev/blackmarlin/queue/marlin_queue.sql")
            .readAllBytes(), StandardCharsets.UTF_8);
        db.update("drop table if exists marlin_queue_jobs");
        for (String statement : schema.replaceAll("(?m)^--.*$", "").split(";")) {
            if (!statement.isBlank()) {
                db.update(statement);
            }
        }
    }

    @AfterAll
    static void close() {
        db.close();
    }

    @Override
    QueueStore store() {
        return new DatabaseQueueStore(db);
    }

    @Test
    void aJobAddedInARolledBackTransactionIsNeverQueued() {
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            store.add(job("rolled-back", 0, NOW));
            throw new IllegalStateException("the order failed");
        }));
        db.inTransaction(() -> store.add(job("committed", 0, NOW)));

        assertEquals(1L, store.counts(queue, NOW).get(State.WAITING));
        assertEquals("committed", claim("w").orElseThrow().id());
    }
}
