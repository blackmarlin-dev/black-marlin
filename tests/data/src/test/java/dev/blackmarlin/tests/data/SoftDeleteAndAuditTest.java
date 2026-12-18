package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Memo;
import dev.blackmarlin.tests.data.app.Memo_;
import dev.blackmarlin.tests.data.app.Memos;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** @DeletedAt rows stay in the table but out of every generated read; @CreatedBy and @UpdatedBy name the principal. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class SoftDeleteAndAuditTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from memos");
    }

    private static long rows(Db db) {
        return db.queryOne("select count(*) from memos", row -> row.getLong(1)).orElseThrow();
    }

    @Test
    void deletedRowsStayInTheTableButOutOfReads(Memos memos, Db db) {
        Memo keep = memos.insert(Memo.of("keep"));
        Memo gone = memos.insert(Memo.of("gone"));

        assertTrue(memos.deleteById(gone.id()));
        assertFalse(memos.deleteById(gone.id()), "already deleted");
        assertEquals(2, rows(db), "the row is still there");
        assertEquals(Optional.empty(), memos.findById(gone.id()));
        assertFalse(memos.existsById(gone.id()));
        assertEquals(1, memos.count());
        assertEquals(List.of(keep.id()), memos.findAll().stream().map(Memo::id).toList());
        assertEquals(List.of(), memos.findByBody("gone"));
        assertEquals(List.of("keep"), memos.select().list().stream().map(Memo::body).toList());
        assertEquals(List.of("gone", "keep"), memos.select().withDeleted().orderBy(Memo_.body.asc()).list().stream()
            .map(Memo::body).toList());
        assertEquals(1, memos.select().withDeleted().where(Memo_.deletedAt.isNotNull()).count());

        Memo trashed = memos.trash().getFirst();
        assertEquals("gone", trashed.body());
        assertNotNull(trashed.deletedAt(), "the database clock set it");
        assertEquals(404, assertThrows(HttpStatusException.class, () -> memos.update(new Memo(gone.id(), "edited", null, null,
            null))).status(), "a deleted row can't be updated");

        assertTrue(memos.restoreById(gone.id()));
        assertFalse(memos.restoreById(gone.id()), "already live");
        assertNull(memos.getById(gone.id()).deletedAt());
        assertEquals(2, memos.count());
    }

    @Test
    void everyDeleteMarksRows(Memos memos, Db db) {
        memos.insertAll(List.of(Memo.of("a"), Memo.of("b"), Memo.of("b"), Memo.of("c")));
        assertEquals(2, memos.deleteByBody("b"));
        assertEquals(1, memos.select().where(Memo_.body.eq("a")).delete());
        assertEquals(0, memos.select().where(Memo_.body.eq("a")).delete(), "only live rows are marked");
        assertEquals(1, memos.count());
        assertEquals(4, rows(db));
        assertEquals(List.of("a", "b", "b"), memos.trash().stream().map(Memo::body).toList());
    }

    @Test
    void purgeRemovesTheRowAndUpsertRevivesIt(Memos memos, Db db) {
        Memo memo = memos.insert(Memo.of("draft"));
        memos.deleteById(memo.id());
        Memo revived = memos.upsert(new Memo(memo.id(), "again", null, null, null));
        assertNull(revived.deletedAt(), "upserting a deleted row's id makes it live with the new values");
        assertEquals("again", memos.getById(memo.id()).body());

        assertTrue(memos.purgeById(memo.id()));
        assertFalse(memos.purgeById(memo.id()));
        assertEquals(0, rows(db));
    }

    @Test
    @SuppressWarnings("unchecked")
    void authorsComeFromThePrincipal(TestClient client, Memos memos) {
        TestResponse created = client.as(TestUser.of("ada")).post("/memos",
            Map.of("body", "plan", "createdBy", "mallory", "updatedBy", "mallory"));
        assertEquals(201, created.status(), created.body());
        Map<String, Object> memo = (Map<String, Object>) created.json();
        assertEquals("ada", memo.get("createdBy"), "a request body can't claim someone else wrote it");
        assertEquals("ada", memo.get("updatedBy"));

        TestResponse edited = client.as(TestUser.of("bob")).put("/memos/" + memo.get("id"), Map.of("body", "plan v2"));
        assertEquals(200, edited.status(), edited.body());
        Map<String, Object> after = (Map<String, Object>) edited.json();
        assertEquals("ada", after.get("createdBy"), "update never changes who created it");
        assertEquals("bob", after.get("updatedBy"));

        Memo imported = memos.insert(new Memo(null, "from the old system", "importer", "importer", null));
        assertEquals("importer", imported.createdBy(), "outside a request, the record's own value is kept");
    }
}
