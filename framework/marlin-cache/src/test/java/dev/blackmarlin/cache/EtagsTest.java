package dev.blackmarlin.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.cache.app.Catalogue;
import dev.blackmarlin.cache.app.EtagTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import org.junit.jupiter.api.Test;

/** A route answering with a @Cached value sends the entry's version as its ETag (ADR 0043). */
class EtagsTest {

    @Test
    void aCachedAnswerIsTaggedWithItsEntrysVersionUntilItsEvicted() throws Exception {
        try (TestApp app = TestApp.start(EtagTestModule.class)) {
            // The miss is written and hashed like any answer; the hits carry the entry's version.
            TestResponse miss = app.client().get("/products/1");
            assertEquals(200, miss.status());
            String hashed = miss.header("ETag").orElseThrow();
            String version = app.client().get("/products/1").header("ETag").orElseThrow();
            assertNotEquals(hashed, version);
            assertTrue(version.startsWith("\"vproducts."), version);
            assertEquals(version, app.client().get("/products/1").header("ETag").orElseThrow(), "the same entry, the same version");

            TestResponse unchanged = app.client().withHeader("If-None-Match", version).get("/products/1");
            assertEquals(304, unchanged.status());
            assertEquals("", unchanged.body());

            // Stored again after an eviction: a new version, so the client's copy is refreshed.
            app.get(Catalogue.class).rename(1, "renamed");
            app.client().get("/products/1");
            TestResponse changed = app.client().withHeader("If-None-Match", version).get("/products/1");
            assertEquals(200, changed.status());
            assertNotEquals(version, changed.header("ETag").orElseThrow());
            assertEquals(2, app.get(Catalogue.class).loads.get());
        }
    }
}
