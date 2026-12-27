package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.errors.DatabaseException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;

/** Which database errors mean "try again shortly" (ADR 0082). */
class DataExceptionTest {

    private static DataException withState(String state) {
        return new DataException("failed", new SQLException("the driver's message", state));
    }

    @Test
    void connection_states_and_overload_are_unavailable() {
        for (String state : new String[] {"08001", "08006", "08S01", "53300", "57P01", "57P03"}) {
            assertTrue(withState(state).unavailable(), state);
        }
    }

    @Test
    void failed_statements_and_wrong_logins_are_not() {
        for (String state : new String[] {"23505", "42P01", "40001", "28P01", "22001"}) {
            assertFalse(withState(state).unavailable(), state);
        }
        assertFalse(new DataException("Interrupted while waiting for a connection", new InterruptedException()).unavailable());
        assertFalse(new DataException("no cause", null).unavailable());
    }

    @Test
    void a_refused_connection_or_a_full_pool_is_unavailable() {
        var refused = new SQLException("Connection refused", null, new ConnectException("Connection refused"));
        assertTrue(new DataException("Cannot connect to jdbc:postgresql://db/app", refused).unavailable());
        assertTrue(new DataException("pool", new SQLTransientConnectionException("timed out")).unavailable());
        assertTrue(new DataException("No database connection free after 100 ms.", null, true).unavailable());
    }

    @Test
    void a_pool_with_no_connection_free_in_time_says_so() throws Exception {
        Db db = Db.builder().url("jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1")
            .poolSize(1).acquireTimeoutMs(100).build();
        var holding = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> db.inTransaction(tx -> {
            holding.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        try {
            holding.await();
            DataException full = org.junit.jupiter.api.Assertions.assertThrows(DataException.class, () -> db.update("select 1"));
            assertTrue(full.unavailable(), full.getMessage());
        } finally {
            release.countDown();
            holder.join();
            db.close();
        }
    }

    @Test
    void it_is_a_database_exception_found_through_wrappers() {
        DataException down = withState("08006");
        RuntimeException wrapped = new IllegalStateException("couldn't save the order", down);
        assertEquals(down, DatabaseException.unavailableIn(wrapped).orElseThrow());
        assertTrue(DatabaseException.unavailableIn(new IllegalStateException("x", withState("23505"))).isEmpty());
        assertEquals("sql", down.store(), "a plain SQLException names no driver");
    }
}
