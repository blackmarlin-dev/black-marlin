package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.validation.ValidationException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What a duplicate answers: the entity and fields in words, or the @Unique message. */
class ConflictWordingTest {

    private static DataException duplicate(String constraint) {
        return new DataException("insert failed", new SQLException(
            "ERROR: duplicate key value violates unique constraint \"" + constraint + "\"", "23505"));
    }

    @Test
    void namesBecomeWords() {
        assertEquals("bookmark", Repositories.words("Bookmark"));
        assertEquals("bookmark list", Repositories.words("BookmarkList"));
        assertEquals("owner ID", Repositories.words("ownerId"));
        assertEquals("URL", Repositories.words("url"));
        assertEquals("API key", Repositories.words("APIKey"));
        assertEquals("national ID", Repositories.words("national_id"));
    }

    @Test
    void aDuplicateNamesTheFieldsInWordsOrSaysTheMessage() {
        Map<String, List<String>> unique = Map.of("bookmarks_owner_id_url_key", List.of("ownerId", "url"));
        var plain = (ValidationException) Repositories.translate(duplicate("bookmarks_owner_id_url_key"), "Bookmark", unique);
        assertEquals("Another bookmark already has this owner ID and URL.", plain.getMessage());
        assertEquals(409, plain.status());

        var custom = (ValidationException) Repositories.translate(duplicate("bookmarks_owner_id_url_key"), "Bookmark", unique,
            Map.of("bookmarks_owner_id_url_key", "You've already saved this link."));
        assertEquals("You've already saved this link.", custom.getMessage());
        assertEquals("ownerId", custom.violations().getFirst().field(), "fields still say which inputs are taken");

        RuntimeException other = Repositories.translate(duplicate("bookmarks_pkey"), "BookmarkList", unique);
        assertEquals("Another bookmark list already has this ID or another unique value (bookmarks_pkey).", other.getMessage());
    }
}
