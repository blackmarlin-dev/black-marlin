package com.example.shelf.bookmarks.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** One app serves every test in this class; each test signs in its own accounts. */
@MarlinTest(AppModule.class)
class BookmarksControllerTest {

    /** Registers an account and returns a client that calls as it. */
    static TestClient signedIn(TestClient client, String email) {
        var account = Map.of("email", email, "password", "correct horse battery");
        assertEquals(201, client.post("/auth/register", account).status());
        var tokens = client.post("/auth/sign-in", account).json(Map.class);
        return client.withHeader("Authorization", "Bearer " + tokens.get("accessToken"));
    }

    @Test
    void createsReadsUpdatesAndDeletes(TestClient client) {
        var ada = signedIn(client, "ada@bookmarks.test");
        var created = ada.post("/bookmarks", Map.of("url", "https://openjdk.org", "title", "OpenJDK"));
        assertEquals(201, created.status());
        Bookmark row = created.json(Bookmark.class);

        assertEquals("OpenJDK", ada.get("/bookmarks/" + row.id()).json(Bookmark.class).title());
        var renamed = Map.of("url", "https://openjdk.org", "title", "The OpenJDK project");
        assertEquals(200, ada.put("/bookmarks/" + row.id(), renamed).status());
        assertEquals(204, ada.delete("/bookmarks/" + row.id()).status());
        assertEquals(404, ada.get("/bookmarks/" + row.id()).status());
    }

    @Test
    void everyoneSeesOnlyTheirOwn(TestClient client) {
        var bob = signedIn(client, "bob@bookmarks.test");
        var cy = signedIn(client, "cy@bookmarks.test");
        Bookmark bobs = bob.post("/bookmarks", Map.of("url", "https://dev.java", "title", "dev.java")).json(Bookmark.class);

        assertEquals("[]", cy.get("/bookmarks").body());
        assertEquals(404, cy.get("/bookmarks/" + bobs.id()).status());
        assertEquals(404, cy.delete("/bookmarks/" + bobs.id()).status());
        // The same link is Cy's to save too.
        assertEquals(201, cy.post("/bookmarks", Map.of("url", "https://dev.java", "title", "dev.java")).status());
    }

    @Test
    void strangersAreAskedToSignIn(TestClient client) {
        assertEquals(401, client.get("/bookmarks").status());
    }

    @Test
    void rejectsAMissingTitleAndAnAddressThatIsntOnTheWeb(TestClient client) {
        var dee = signedIn(client, "dee@bookmarks.test");
        var response = dee.post("/bookmarks", Map.of("url", "openjdk.org"));
        assertEquals(400, response.status());
        assertTrue(response.body().contains("\"field\":\"title\""), response.body());
        assertTrue(response.body().contains("must start with http:// or https://"), response.body());
    }

    @Test
    void refusesTheSameAddressTwice(TestClient client) {
        var eve = signedIn(client, "eve@bookmarks.test");
        var first = Map.of("url", "https://dev.java/learn", "title", "Learn Java");
        assertEquals(201, eve.post("/bookmarks", first).status());
        var again = eve.post("/bookmarks", first);
        assertEquals(409, again.status());
        assertTrue(again.body().contains("\"field\":\"url\""), again.body());
    }
}
