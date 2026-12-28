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
        url = settings.get("db.url");
        user = settings.get("db.user");
        password = settings.get("db.password");
        db.update("drop table if exists marlin_queue_jobs");
        migrate(db, "marlin_queue.sql");
        migrate(db, "marlin_queue_trace.sql");
    }

    static String url;
    static String user;
    static String password;

    private static void migrate(Db db, String file) throws Exception {
        String schema = new String(DatabaseQueueStoreTest.class.getResourceAsStream("/dev/blackmarlin/queue/" + file)
            .readAllBytes(), StandardCharsets.UTF_8);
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
    void aTableFromBeforeTheTraceColumnStillRunsJobs() throws Exception {
        db.update("drop schema if exists before_traces cascade");
        db.update("create schema before_traces");
        try (Db old = Db.builder().url(url + (url.contains("?") ? "&" : "?") + "currentSchema=before_traces")
            .user(user).password(password).build()) {
            migrate(old, "marlin_queue.sql");
            QueueStore store = new DatabaseQueueStore(old);
            store.add(new QueueStore.NewJob(queue, "old", "{}", 0, 3, "none", NOW, NOW, TRACE));
            QueueStore.Claimed claimed = store.claim(queue, NOW, LEASE, "w").orElseThrow();
            assertEquals("old", claimed.id());
            assertEquals(null, claimed.trace(), "the job runs, in a new trace");
        } finally {
            db.update("drop schema if exists before_traces cascade");
        }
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
