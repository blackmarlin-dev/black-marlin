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
    void badIdsAreRejectedWithAProblem() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var response = app.client().get("/users/not-a-uuid");
            assertEquals(400, response.status());
            assertTrue(response.body().contains("must be a UUID"));
        }
    }
}
