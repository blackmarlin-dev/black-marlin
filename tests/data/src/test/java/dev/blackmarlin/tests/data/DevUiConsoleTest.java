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

    static Map<String, Object> query(TestClient client, String sql, List<Object> params, boolean explain) {
        return query(client, sql, params, explain, "text");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> query(TestClient client, String sql, List<Object> params, boolean explain, String plan) {
        TestResponse response = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/query",
            Map.of("sql", sql, "params", params, "explain", explain, "plan", plan));
        assertEquals(200, response.status(), response.body());
        return (Map<String, Object>) response.json();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> first(Map<String, Object> answer) {
        assertNull(answer.get("error"), String.valueOf(answer));
        return ((List<Map<String, Object>>) answer.get("results")).getFirst();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> edit(TestClient client, int status, Map<String, Object> change) {
        TestResponse response = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/edit", change);
        assertEquals(status, response.status(), response.body());
        return (Map<String, Object>) response.json();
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
        void anErrorSaysWhereAndWhy(TestClient client) {
            Map<String, Object> answer = query(client, "select totl from orders", List.of(), false);
            assertEquals("42703", answer.get("sqlState"), String.valueOf(answer));
            assertEquals(8, ((Number) answer.get("position")).intValue(), "1-based, at totl");
            assertEquals("column \"totl\" does not exist", answer.get("error"));

            Map<String, Object> explained = query(client, "select totl from orders", List.of(), true);
            assertEquals(8, ((Number) explained.get("position")).intValue(), "the explain prefix isn't counted");
        }

        @Test
        @SuppressWarnings("unchecked")
        void theSchemaListsEveryTableWithItsKeysAndIndexes(TestClient client) {
            Map<String, Object> schema = (Map<String, Object>) client.withHeader("X-Marlin-Dev", "1").get("/_marlin/api/data/schema").json();
            Map<String, Object> connection = (Map<String, Object>) schema.get("connection");
            assertEquals("public", connection.get("schema"));
            assertTrue(String.valueOf(connection.get("version")).matches("\\d+(\\.\\d+)?"), String.valueOf(connection));
            assertEquals(false, connection.get("writes"));
            Map<String, Object> pub = ((List<Map<String, Object>>) schema.get("schemas")).stream()
                .filter(s -> s.get("name").equals("public")).findFirst().orElseThrow();
            Map<String, Map<String, Object>> tables = new java.util.HashMap<>();
            ((List<Map<String, Object>>) pub.get("tables")).forEach(t -> tables.put((String) t.get("name"), t));
            Map<String, Object> orders = tables.get("orders");
            assertEquals("table", orders.get("kind"));
            assertEquals(List.of("id"), orders.get("primaryKey"));
            Map<String, Object> total = ((List<Map<String, Object>>) orders.get("columns")).stream()
                .filter(c -> c.get("name").equals("total")).findFirst().orElseThrow();
            assertEquals("numeric(12,2)", total.get("type"));
            assertEquals(false, total.get("nullable"));
            assertTrue(String.valueOf(orders.get("indexes")).contains("orders_reference_key"), String.valueOf(orders.get("indexes")));
            Map<String, Object> fk = ((List<Map<String, Object>>) tables.get("books").get("foreignKeys")).stream()
                .filter(f -> f.get("columns").equals(List.of("author_id"))).findFirst().orElseThrow();
            assertEquals("authors", fk.get("table"));
            assertEquals(List.of("id"), fk.get("references"));
            Map<String, Object> events = tables.get("events");
            assertEquals("by default", ((List<Map<String, Object>>) events.get("columns")).getFirst().get("identity"));
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> rows(TestClient client, Map<String, Object> ask) {
            TestResponse response = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/rows", ask);
            assertEquals(200, response.status(), response.body());
            return (Map<String, Object>) response.json();
        }

        @Test
        @SuppressWarnings("unchecked")
        void aTablePageIsFilteredSortedAndCounted(TestClient client, Db db) {
            db.update("delete from tags");
            for (String label : List.of("ada", "bea", "cid", "dan_x", "dana")) {
                db.update("insert into tags (id, label) values (?, ?)", UUID.randomUUID(), label);
            }
            // max-rows is 2 here, so a page holds two rows at most.
            Map<String, Object> first = rows(client, Map.of("schema", "public", "table", "tags", "limit", 50,
                "sort", List.of(Map.of("column", "label", "desc", true))));
            assertEquals("[[dana], [dan_x]]", String.valueOf(((List<List<Object>>) first.get("rows")).stream().map(r -> r.subList(1, 2)).toList()));
            assertEquals(5, ((Number) first.get("total")).intValue());
            assertEquals(true, first.get("totalExact"));
            assertEquals(List.of("id"), first.get("key"));
            assertTrue(String.valueOf(first.get("sql")).startsWith("select * from \"public\".\"tags\" order by \"label\" desc, \"id\" limit 2"),
                String.valueOf(first.get("sql")));

            Map<String, Object> next = rows(client, Map.of("schema", "public", "table", "tags", "offset", 2,
                "sort", List.of(Map.of("column", "label", "desc", true))));
            assertEquals("cid", ((List<List<Object>>) next.get("rows")).getFirst().get(1));

            // _ is a character to match, not a wildcard.
            Map<String, Object> filtered = rows(client, Map.of("schema", "public", "table", "tags",
                "filters", List.of(Map.of("column", "label", "op", "contains", "value", "N_"))));
            assertEquals(1, ((Number) filtered.get("total")).intValue(), String.valueOf(filtered));
            Map<String, Object> exact = rows(client, Map.of("schema", "public", "table", "tags",
                "filters", List.of(Map.of("column", "label", "op", "=", "value", "bea"))));
            assertEquals(List.of("bea"), exact.get("params"));
            assertEquals(1, ((Number) exact.get("total")).intValue());
        }

        @Test
        void aTablePageNamesWhatIsWrong(TestClient client) {
            TestResponse table = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/rows", Map.of("schema", "public", "table", "nope"));
            assertEquals(404, table.status());
            assertTrue(table.body().contains("refresh the schema"), table.body());
            TestResponse column = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/rows", Map.of("schema", "public", "table", "tags",
                "sort", List.of(Map.of("column", "label; drop table tags"))));
            assertEquals(400, column.status());
            assertTrue(column.body().contains("has no column"), column.body());
            Map<String, Object> badValue = rows(client, Map.of("schema", "public", "table", "events",
                "filters", List.of(Map.of("column", "weight", "op", ">", "value", "heavy"))));
            assertEquals("22P02", badValue.get("sqlState"), String.valueOf(badValue));
        }

        @Test
        void rowsCantBeChangedWithWritesOff(TestClient client) {
            Map<String, Object> refused = edit(client, 409, Map.of("schema", "public", "table", "tags", "op", "insert", "values", Map.of("label", "x")));
            assertTrue(String.valueOf(refused.get("detail")).contains("marlin.dev.console.writes: true"), String.valueOf(refused));
        }

        @Test
        @SuppressWarnings("unchecked")
        void aPlanCanComeAsJsonForTheTree(TestClient client) {
            Map<String, Object> plan = first(query(client, "select * from tags where label = 'ada'", List.of(), true, "json"));
            Object parsed = dev.blackmarlin.core.json.Json.parse((String) ((List<List<Object>>) plan.get("rows")).getFirst().getFirst());
            Map<String, Object> top = (Map<String, Object>) ((List<Object>) parsed).getFirst();
            assertTrue(((Map<String, Object>) top.get("Plan")).containsKey("Actual Total Time"), String.valueOf(top));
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
        @SuppressWarnings("unchecked")
        void browsingSeesUncommittedChangesAndAFailedPageKeepsThem(TestClient client, Db db) {
            db.update("delete from tags");
            query(client, "insert into tags (id, label) values (gen_random_uuid(), 'ivy')", List.of(), false);
            TestResponse page = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/rows", Map.of("schema", "public", "table", "tags"));
            Map<String, Object> rows = (Map<String, Object>) page.json();
            assertEquals(1, ((Number) rows.get("total")).intValue(), String.valueOf(rows));
            assertEquals(true, rows.get("pending"));

            Map<String, Object> failed = (Map<String, Object>) client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/rows",
                Map.of("schema", "public", "table", "events", "filters", List.of(Map.of("column", "weight", "op", "=", "value", "x")))).json();
            assertEquals("22P02", failed.get("sqlState"));
            assertEquals(true, failed.get("pending"), "the changes still wait");
            assertEquals(200, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/commit", Map.of()).status());
            assertEquals(1, count(db, "ivy"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void aRowIsChangedByItsKeyAndWaitsForCommit(TestClient client, Db db) {
            db.update("delete from tags");
            UUID id = UUID.randomUUID();
            db.update("insert into tags (id, label) values (?, 'jo')", id);
            Map<String, Object> changed = edit(client, 200, Map.of("schema", "public", "table", "tags", "op", "update",
                "key", Map.of("id", id.toString()), "values", Map.of("label", "joy")));
            assertEquals(true, changed.get("pending"));
            assertEquals("update \"public\".\"tags\" set \"label\" = ? where \"id\" = ? returning *", changed.get("sql"));
            assertEquals(List.of("joy", id.toString()), changed.get("params"));
            assertEquals("joy", ((List<Object>) changed.get("row")).get(1));
            assertEquals(0, count(db, "joy"), "nobody else sees it before Commit");

            Map<String, Object> added = edit(client, 200, Map.of("schema", "public", "table", "tags", "op", "insert",
                "values", Map.of("id", UUID.randomUUID().toString(), "label", "kim")));
            assertEquals("kim", ((List<Object>) added.get("row")).get(1));
            edit(client, 200, Map.of("schema", "public", "table", "tags", "op", "delete", "key", Map.of("id", id.toString())));

            assertEquals(200, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/commit", Map.of()).status());
            assertEquals(0, count(db, "joy"), "updated, then deleted");
            assertEquals(1, count(db, "kim"));
        }

        @Test
        void aFailedChangeUndoesOnlyItself(TestClient client, Db db) {
            db.update("delete from tags");
            edit(client, 200, Map.of("schema", "public", "table", "tags", "op", "insert", "values", Map.of("id", UUID.randomUUID().toString(), "label", "lee")));
            Map<String, Object> failed = edit(client, 200, Map.of("schema", "public", "table", "tags", "op", "insert",
                "values", Map.of("id", UUID.randomUUID().toString())));
            assertEquals("23502", failed.get("sqlState"), String.valueOf(failed));
            assertEquals(true, failed.get("pending"));
            assertTrue(String.valueOf(failed.get("note")).contains("Only this change"), String.valueOf(failed));

            Map<String, Object> gone = edit(client, 409, Map.of("schema", "public", "table", "tags", "op", "delete",
                "key", Map.of("id", UUID.randomUUID().toString())));
            assertTrue(String.valueOf(gone.get("detail")).contains("has that key now"), String.valueOf(gone));
            assertEquals(200, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/data/commit", Map.of()).status());
            assertEquals(1, count(db, "lee"));
        }

        @Test
        void changesNeedAKeyAndAWritableColumn(TestClient client, Db db) {
            db.update("create table if not exists console_no_key (x integer)");
            db.update("create table if not exists console_generated (id integer primary key, twice integer generated always as (id * 2) stored)");
            Map<String, Object> noKey = edit(client, 409, Map.of("schema", "public", "table", "console_no_key", "op", "delete", "key", Map.of("x", 1)));
            assertTrue(String.valueOf(noKey.get("detail")).contains("has no primary key"), String.valueOf(noKey));
            Map<String, Object> partKey = edit(client, 400, Map.of("schema", "public", "table", "tags", "op", "update",
                "key", Map.of("label", "x"), "values", Map.of("label", "y")));
            assertTrue(String.valueOf(partKey.get("detail")).contains("whole primary key: id"), String.valueOf(partKey));
            Map<String, Object> computed = edit(client, 400, Map.of("schema", "public", "table", "console_generated", "op", "update",
                "key", Map.of("id", 1), "values", Map.of("twice", 3)));
            assertTrue(String.valueOf(computed.get("detail")).contains("computed by Postgres"), String.valueOf(computed));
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
