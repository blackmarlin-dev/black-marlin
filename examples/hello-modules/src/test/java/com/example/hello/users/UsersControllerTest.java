package com.example.hello.users;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.hello.AppModule;
import dev.blackmarlin.testing.TestApp;
import java.util.Map;
import org.junit.jupiter.api.Test;

class UsersControllerTest {

    @Test
    void listsCreatesAndFetchesUsers() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var client = app.client();
            assertEquals(200, client.get("/users").status());

            var denied = client.post("/users", Map.of("name", "Grace Hopper", "email", "grace@example.com"));
            assertEquals(401, denied.status());

            var created = client.withHeader("X-Api-Key", "test-key")
                .post("/users", Map.of("name", "Grace Hopper", "email", "grace@example.com"));
            assertEquals(201, created.status());
            User user = created.json(User.class);

            assertEquals("Grace Hopper", client.get("/users/" + user.id()).json(User.class).name());
        }
    }

    @Test
    void retryingACreateWithTheSameKeyReturnsTheSameUser() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var client = app.client().withHeader("X-Api-Key", "test-key").withHeader("Idempotency-Key", "signup-7f3c");
            Map<String, String> body = Map.of("name", "Ada Lovelace", "email", "ada.l@example.com");

            var first = client.post("/users", body);
            var retry = client.post("/users", body);

            assertEquals(201, first.status());
            assertEquals(201, retry.status(), "without the key, the retry would be a 409 for the duplicate email");
            assertEquals(first.json(User.class).id(), retry.json(User.class).id());
            assertEquals("true", retry.header("Idempotent-Replayed").orElseThrow());

            var reused = client.post("/users", Map.of("name", "Someone Else", "email", "else@example.com"));
            assertEquals(422, reused.status());
        }
    }

    @Test
    void usersConfigCapsSignUpsAndBlocksDomains() {
        // The repository starts with Ada, so a cap of 2 leaves room for one sign-up.
        try (TestApp app = TestApp.builder(AppModule.class).property("users.max-users", "2").start()) {
            var client = app.client().withHeader("X-Api-Key", "test-key");
            assertEquals(400, client.post("/users", Map.of("name", "Spam", "email", "x@mailinator.com")).status());
            assertEquals(201, client.post("/users", Map.of("name", "Grace Hopper", "email", "grace@example.com")).status());
            var full = client.post("/users", Map.of("name", "Alan Turing", "email", "alan@example.com"));
            assertEquals(409, full.status());
            assertTrue(full.body().contains("already has 2 users"), full.body());
        }
    }

    @Test
    void aTypoUnderUsersStopsStartupAndNamesTheKey() {
        var e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
            () -> TestApp.builder(AppModule.class).property("users.max-user", "5").start().close());
        assertTrue(e.getMessage().contains("users.max-user isn't a key of UsersConfig (from command line). Did you mean users.max-users?"),
            e.getMessage());
    }

    @Test
    void badIdsAreRejectedWithAProblem() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var response = app.client().get("/users/not-a-uuid");
            assertEquals(400, response.status());
            assertTrue(response.body().contains("must be a UUID"));
        }
    }

    @Test
    void invalidBodiesListEveryProblem() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var response = app.client().withHeader("X-Api-Key", "test-key")
                .post("/users", Map.of("name", " ", "email", "not-an-email"));
            assertEquals(400, response.status());
            assertEquals("application/problem+json", response.header("Content-Type").orElseThrow());
            Map<?, ?> problem = (Map<?, ?>) response.json();
            assertEquals("2 fields are invalid: name, email", problem.get("detail"));
            assertEquals(java.util.List.of(
                Map.of("field", "name", "message", "must not be blank"),
                Map.of("field", "email", "message", "must be a valid email address")), problem.get("errors"));
        }
    }

    @Test
    void missingFieldsAreRequired() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var response = app.client().withHeader("X-Api-Key", "test-key").post("/users", Map.of("name", "Ada"));
            assertEquals(400, response.status());
            assertTrue(response.body().contains("\"detail\":\"email is required\""), response.body());
        }
    }

    @Test
    void queryParametersAreValidatedToo() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var response = app.client().get("/users?email=nope");
            assertEquals(400, response.status());
            assertTrue(response.body().contains("email must be a valid email address"), response.body());
        }
    }
}
