package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.tests.data.app.DataTestModule;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** The Dev UI's SQL console (ADR 0042): read-only, on its own connection, dev profile only. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
class DevUiConsoleTest {

    @SuppressWarnings("unchecked")
    static Map<String, Object> query(TestClient client, String sql, List<Object> params, boolean explain) {
        TestResponse response = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/query",
            Map.of("sql", sql, "params", params, "explain", explain));
        assertEquals(200, response.status(), response.body());
        return (Map<String, Object>) response.json();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> first(Map<String, Object> answer) {
        assertNull(answer.get("error"), String.valueOf(answer));
        return ((List<Map<String, Object>>) answer.get("results")).getFirst();
    }

    @Nested
    @MarlinTest(value = DataTestModule.class, profiles = "dev", properties = "marlin.dev.console.max-rows=2")
    class InDev {

        @Test
        @SuppressWarnings("unchecked")
        void itRunsQueriesWithParametersAndCapsTheRows(TestClient client, Db db) {
            db.update("delete from tags");
            for (String label : List.of("ada", "bea", "cid")) {
                db.update("insert into tags (id, label) values (?, ?)", UUID.randomUUID(), label);
            }
            Map<String, Object> rows = first(query(client, "select label from tags order by label", List.of(), false));
            assertEquals(List.of(List.of("ada"), List.of("bea")), rows.get("rows"));
            assertEquals(1, ((Number) rows.get("more")).intValue(), "the third row is counted, not sent");
            assertEquals("text", ((List<Map<String, Object>>) rows.get("columns")).getFirst().get("type"));

            Map<String, Object> one = first(query(client, "select label, 2 as n, null as nothing from tags where label = ?",
                List.of("bea"), false));
            // JSON numbers come back as Long or Double, so compare the text.
            assertEquals("[[bea, 2, null]]", String.valueOf(one.get("rows")));
        }

        @Test
        void writesAreRefusedAndNamedTheSwitch(TestClient client, Db db) {
            Map<String, Object> answer = query(client, "insert into tags (id, label) values (gen_random_uuid(), 'dan')", List.of(), false);
            assertEquals("25006", answer.get("sqlState"), String.valueOf(answer));
            assertTrue(String.valueOf(answer.get("hint")).contains("marlin.dev.console.writes: true"), String.valueOf(answer));
            assertEquals(0, db.query("select 1 from tags where label = 'dan'", r -> 1).size());
        }

        @Test
        @SuppressWarnings("unchecked")
        void explainAnalyzesReadsAndShowsThePlanOfWrites(TestClient client) {
            Map<String, Object> plan = first(query(client, "select * from tags where label = ?", List.of("ada"), true));
            String text = String.valueOf(((List<List<Object>>) plan.get("rows")).stream().map(r -> r.getFirst()).toList());
            assertTrue(text.contains("actual time"), text);

            Map<String, Object> write = query(client, "delete from tags", List.of(), true);
            assertTrue(String.valueOf(write.get("note")).contains("wasn't run"), String.valueOf(write));
            String writePlan = String.valueOf(((List<Map<String, Object>>) write.get("results")).getFirst().get("rows"));
            assertTrue(writePlan.contains("Delete on tags") && !writePlan.contains("actual time"), writePlan);
        }

        @Test
        void aSlowQueryStopsAtTheTimeout(TestClient client) {
            // 5 s by default; this one sleeps 10.
            Map<String, Object> answer = query(client, "select pg_sleep(10)", List.of(), false);
            assertEquals("57014", answer.get("sqlState"), String.valueOf(answer));
        }

        @Test
        void actionsNeedTheDevHeader(TestClient client) {
            assertEquals(403, client.post("/_marlin/api/data/query", Map.of("sql", "select 1")).status());
        }

        @Test
        @SuppressWarnings("unchecked")
        void theCatalogSaysTheConsoleIsOn(TestClient client) {
            Map<String, Object> catalog = (Map<String, Object>) client.get("/_marlin/api/data").json();
            Map<String, Object> console = (Map<String, Object>) catalog.get("console");
            assertEquals(false, console.get("writes"));
            assertEquals(2, ((Number) console.get("maxRows")).intValue());
        }
    }

    @Nested
    @MarlinTest(value = DataTestModule.class, profiles = "dev", properties = "marlin.dev.console.writes=true")
    class WithWrites {

        private int count(Db db, String label) {
            return db.query("select 1 from tags where label = ?", r -> 1, label).size();
        }

        @Test
        void aChangeWaitsForCommitAndQueriesInBetweenSeeIt(TestClient client, Db db) {
            db.update("delete from tags");
            Map<String, Object> insert = query(client, "insert into tags (id, label) values (gen_random_uuid(), 'eve') returning label",
                List.of(), false);
            assertEquals(true, insert.get("pending"), "insert ... returning reads like a select, but it changed data");
            assertEquals(0, count(db, "eve"), "nobody else sees it yet");
            assertEquals("[[1]]", String.valueOf(first(query(client, "select count(*) from tags where label = 'eve'", List.of(), false))
                .get("rows")), "the console does");

            assertEquals(200, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/commit", Map.of()).status());
            assertEquals(1, count(db, "eve"));
            TestResponse again = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/commit", Map.of());
            assertEquals(409, again.status());
            assertTrue(again.body().contains("no statement has changed data"), again.body());
        }

        @Test
        void rollBackThrowsTheChangeAway(TestClient client, Db db) {
            query(client, "insert into tags (id, label) values (gen_random_uuid(), 'fay')", List.of(), false);
            assertEquals(200, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/rollback", Map.of()).status());
            assertEquals(0, count(db, "fay"));
        }

        @Test
        void aFailureInsideTheTransactionRollsAllOfItBack(TestClient client, Db db) {
            query(client, "insert into tags (id, label) values (gen_random_uuid(), 'gus')", List.of(), false);
            Map<String, Object> failed = query(client, "select * from no_such_table", List.of(), false);
            assertTrue(String.valueOf(failed.get("note")).contains("rolled back"), String.valueOf(failed));
            assertEquals(409, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/commit", Map.of()).status());
            assertEquals(0, count(db, "gus"));
        }

        @Test
        void readsDontOpenATransaction(TestClient client) {
            assertEquals(false, query(client, "select 1", List.of(), false).get("pending"));
        }

        @Test
        void explainOfAWriteChangesNothing(TestClient client, Db db) {
            db.update("insert into tags (id, label) values (gen_random_uuid(), 'hal')");
            Map<String, Object> plan = query(client, "delete from tags where label = 'hal'", List.of(), true);
            assertTrue(String.valueOf(plan.get("results")).contains("actual time"), "with writes on it's analyzed: " + plan);
            assertEquals(false, plan.get("pending"));
            assertEquals(1, count(db, "hal"));
        }
    }

    @Nested
    @MarlinTest(value = DataTestModule.class, profiles = "dev", properties = "marlin.dev.console.enabled=false")
    class SwitchedOff {

        @Test
        void theConsoleIsGoneAndTheRestStays(TestClient client) {
            assertEquals(404, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/query", Map.of("sql", "select 1")).status());
            assertEquals(200, client.get("/_marlin/api/data").status());
        }
    }

    @Nested
    @MarlinTest(value = DataTestModule.class, properties = "marlin.dev.enabled=true")
    class OutsideDev {

        @Test
        void thereIsNoConsole(TestClient client) {
            assertEquals(404, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/query", Map.of("sql", "select 1")).status());
        }
    }
}
