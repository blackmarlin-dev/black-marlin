package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DbTransactionTest {

    private Db db;

    @BeforeEach
    void createTable() {
        db = Db.builder().url("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1").poolSize(4).build();
        db.update("create table accounts (name varchar(20) primary key, balance int not null)");
        db.update("insert into accounts values ('ada', 100), ('bob', 0)");
    }

    @AfterEach
    void close() {
        db.close();
    }

    private int balance(String name) {
        return db.queryOne("select balance from accounts where name = ?", r -> r.getInt(1), name).orElseThrow();
    }

    private void move(int amount) {
        db.update("update accounts set balance = balance - ? where name = 'ada'", amount);
        db.update("update accounts set balance = balance + ? where name = 'bob'", amount);
    }

    @Test
    void callsInsideATransactionCommitTogether() {
        db.inTransaction(() -> {
            move(30);
            assertTrue(db.inTransaction());
            return null;
        });
        assertEquals(70, balance("ada"));
        assertEquals(30, balance("bob"));
        assertFalse(db.inTransaction());
    }

    @Test
    void afterCommitActionsRunOnlyOnceTheTransactionCommits() {
        List<String> ran = new java.util.ArrayList<>();
        db.afterCommit(() -> ran.add("no transaction: now"));
        db.inTransaction(() -> {
            db.afterCommit(() -> ran.add("first, sees the commit: " + balance("bob")));
            db.inTransaction(() -> {
                move(30);
                db.afterCommit(() -> {
                    throw new IllegalStateException("one action fails");
                });
                db.afterCommit(() -> ran.add("nested, after the outer commit"));
                return null;
            });
            assertEquals(List.of("no transaction: now"), ran, "nothing runs before the commit");
            return null;
        });
        assertEquals(List.of("no transaction: now", "first, sees the commit: 30", "nested, after the outer commit"), ran);

        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            db.afterCommit(() -> ran.add("rolled back"));
            throw new IllegalStateException("card declined");
        }));
        assertEquals(3, ran.size(), "a rollback drops its actions");
    }

    @Test
    void anExceptionRollsBackEveryCallInTheTransaction() {
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            move(30);
            throw new IllegalStateException("card declined");
        }));
        assertEquals(100, balance("ada"));
        assertEquals(0, balance("bob"));
    }

    @Test
    void checkedExceptionsRollBackAndPassThroughUnwrapped() {
        IOException thrown = assertThrows(IOException.class, () -> db.<Void, IOException>inTransaction(() -> {
            move(30);
            throw new IOException("ledger unavailable");
        }));
        assertEquals("ledger unavailable", thrown.getMessage());
        assertEquals(100, balance("ada"));
    }

    @Test
    void nestedTransactionsJoinTheOuterOne() {
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            db.inTransaction(() -> {
                move(30);
                return null;
            });
            throw new IllegalStateException("fails after the inner work finished");
        }));
        assertEquals(100, balance("ada"), "the inner work didn't commit on its own");
    }

    @Test
    void theTxStyleJoinsToo() {
        db.inTransaction(() -> db.inTransaction(tx -> tx.update("update accounts set balance = 1 where name = 'bob'")));
        assertEquals(1, balance("bob"));
    }

    @Test
    void otherThreadsDontSeeUncommittedWork() throws Exception {
        CountDownLatch moved = new CountDownLatch(1);
        CountDownLatch checked = new CountDownLatch(1);
        AtomicReference<Integer> seenElsewhere = new AtomicReference<>();
        Thread other = Thread.ofVirtual().start(() -> {
            try {
                moved.await(5, TimeUnit.SECONDS);
                seenElsewhere.set(balance("bob"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                checked.countDown();
            }
        });
        db.inTransaction(() -> {
            move(30);
            moved.countDown();
            checked.await(5, TimeUnit.SECONDS);
            return null;
        });
        other.join();
        assertEquals(0, seenElsewhere.get(), "another thread runs its own transaction");
        assertEquals(30, balance("bob"));
    }

    @Test
    void aConnectionIsReturnedAfterEveryOutcome() {
        for (int i = 0; i < 10; i++) {
            assertThrows(RuntimeException.class, () -> db.inTransaction(() -> {
                throw new RuntimeException("x");
            }));
        }
        assertEquals(List.of(100), db.query("select balance from accounts where name = 'ada'", r -> r.getInt(1)),
            "a pool of 4 still works after 10 failed transactions");
    }

    @Test
    void singleStatementsRunOnTheirOwnAndAFailureLeavesThePoolUsable() {
        // Pool of 4: more failures than connections would starve it if failures leaked connections.
        for (int i = 0; i < 10; i++) {
            DataException duplicate = assertThrows(DataException.class,
                () -> db.update("insert into accounts values ('ada', 1)"));
            assertTrue(duplicate.getMessage().contains("Update failed"), duplicate.getMessage());
        }
        db.update("update accounts set balance = 5 where name = 'bob'");
        assertEquals(5, balance("bob"), "committed without a transaction");
        // A transaction after autocommit statements still rolls back as a unit.
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            move(50);
            throw new IllegalStateException("undo");
        }));
        assertEquals(100, balance("ada"));
    }
}
