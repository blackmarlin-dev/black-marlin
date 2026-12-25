package dev.blackmarlin.core.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

class QueryLogTest {

    @Test
    void statementsKnowWhenTheyStartedInTheirLog() {
        QueryLog request = QueryLog.create();
        QueryLog[] inner = new QueryLog[1];
        QueryLog.run(request, () -> {
            QueryLog.record("select 1", 1_000, 1);
            // parkNanos may return early, so wait until 2 ms have really passed.
            long until = System.nanoTime() + 2_000_000;
            while (System.nanoTime() < until) {
                LockSupport.parkNanos(until - System.nanoTime());
            }
            inner[0] = QueryLog.capture(() -> QueryLog.record("select 2", 500_000, -1));
        });

        List<QueryLog.Statement> all = request.statements();
        assertEquals(List.of("select 1", "select 2"), all.stream().map(QueryLog.Statement::sql).toList());
        assertTrue(all.get(1).start() > all.get(0).start() + 1_000_000, "in the order they ran: " + all);
        assertTrue(all.get(1).failed());

        QueryLog.Statement captured = inner[0].statements().getFirst();
        assertTrue(captured.start() < all.get(1).start(), "a captured log counts from its own start: " + captured);
        assertEquals(500_000, captured.nanos());
    }
}
