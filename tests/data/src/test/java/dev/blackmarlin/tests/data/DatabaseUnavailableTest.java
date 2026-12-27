package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** A request that finds no database connection answers 503 with Retry-After (ADR 0082). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(value = DataTestModule.class, properties = "db.pool-size=1")
class DatabaseUnavailableTest {

    @Test
    void noConnectionFreeAnswers503ThenTheNextRequestWorks(Db db, TestClient client) throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // The pool's only connection, held by a long transaction.
        Thread holder = Thread.ofVirtual().start(() -> db.inTransaction(tx -> {
            holding.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        TestResponse down;
        try {
            holding.await();
            down = client.get("/books/authors");
        } finally {
            release.countDown();
            holder.join();
        }
        assertEquals(503, down.status(), down.body());
        assertEquals("5", down.header("Retry-After").orElse(null));
        assertTrue(down.body().contains("\"status\":503"), down.body());
        // Tests show the full message, as dev does; production gives "The database is unavailable."
        assertTrue(down.body().contains("No database connection free after"), down.body());

        assertEquals(200, client.get("/books/authors").status());
    }
}
