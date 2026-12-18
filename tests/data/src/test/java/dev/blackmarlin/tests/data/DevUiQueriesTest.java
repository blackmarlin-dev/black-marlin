package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.testing.TestClient;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** The Dev UI's query timeline: each request's SQL, in order, with loops called out. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(value = DataTestModule.class, properties = {"marlin.dev.enabled=true", "marlin.query-budget.on-exceeded=log"})
class DevUiQueriesTest {

    @Test
    @SuppressWarnings("unchecked")
    void theDevUiListsTheSqlEachRequestRan(TestClient client, Db db) {
        db.update("delete from chapters");
        db.update("delete from covers");
        db.update("delete from book_notes");
        db.update("delete from books");
        db.update("delete from authors");
        UUID ada = UUID.randomUUID();
        db.update("insert into authors (id, name) values (?, 'Ada')", ada);
        for (String title : List.of("Engines", "Notes", "Tables")) {
            db.update("insert into books (id, author_id, title) values (?, ?, ?)", UUID.randomUUID(), ada, title);
        }

        assertEquals(200, client.get("/books/authors-in-a-loop").status());
        assertEquals(200, client.get("/books/authors").status());
        assertEquals(200, client.get("/_marlin/api/routes").status());

        Map<String, Object> page = (Map<String, Object>) client.get("/_marlin/api/queries").json();
        List<Map<String, Object>> requests = (List<Map<String, Object>>) page.get("requests");
        assertEquals(List.of("/books/authors", "/books/authors-in-a-loop"),
            requests.stream().limit(2).map(r -> r.get("path")).toList(), "newest first, and no Dev UI requests");

        Map<String, Object> loop = requests.get(1);
        assertEquals("/books/authors-in-a-loop", loop.get("route"));
        List<Map<String, Object>> statements = (List<Map<String, Object>>) loop.get("statements");
        assertEquals(((Number) loop.get("count")).intValue(), statements.size());
        assertTrue(statements.getFirst().get("sql").toString().startsWith("select"), statements.toString());
        double previous = -1;
        for (Map<String, Object> statement : statements) {
            double start = ((Number) statement.get("startMs")).doubleValue();
            assertTrue(start >= previous, "statements are in the order they ran: " + statements);
            previous = start;
        }
        List<Map<String, Object>> repeated = (List<Map<String, Object>>) loop.get("repeated");
        // Per book: the book by id, its author and its chapters. Each ran once per book, three times.
        assertEquals(3, repeated.size(), repeated.toString());
        assertTrue(repeated.stream().allMatch(r -> ((Number) r.get("times")).intValue() == 3 && r.get("loop").equals(true)), repeated.toString());
        assertTrue(repeated.stream().anyMatch(r -> r.get("sql").toString().startsWith("select id, name from authors")),
            repeated.toString());

        Map<String, Object> shaped = requests.getFirst();
        assertTrue(((List<Map<String, Object>>) shaped.get("repeated")).stream().noneMatch(r -> (Boolean) r.get("loop")),
            "a result shape loads each relation once: " + shaped);
    }
}
