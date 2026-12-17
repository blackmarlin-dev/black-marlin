package com.example.hello.users;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.testing.WithUser;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The testing kit on the example: a slice that starts only UsersModule (and AuthModule, which it
 * imports), providers as test parameters, and a provider replaced for one test.
 */
@MarlinTest(UsersModule.class)
class UsersTestingKitTest {

    @Test
    void providersAndTheClientAreParameters(TestClient client, UsersRepository repository, UsersService service) {
        var created = client.withHeader("X-Api-Key", "test-key")
            .post("/users", Map.of("name", "Katherine Johnson", "email", "katherine@example.com"));
        assertEquals(201, created.status());
        UUID id = created.json(User.class).id();
        assertTrue(repository.findById(id).isPresent(), "the parameter is the app's own repository");
        assertEquals("Katherine Johnson", service.findById(id).name());
    }

    @Test
    @WithUser(subject = "billing-service", roles = "SERVICE")
    void aTestUserStandsInForTheApiKey(TestClient client) {
        assertEquals(201, client.post("/users", Map.of("name", "Dorothy Vaughan", "email", "dorothy@example.com")).status());
    }

    @Test
    void creatingUsersNeedsTheServiceRole(TestClient client) {
        var response = client.as(TestUser.of("ada").roles("READER")).post("/users", Map.of("name", "Ada", "email", "ada@example.com"));
        assertEquals(403, response.status());
        assertTrue(response.body().contains("This route needs role SERVICE."), response.body());
        assertTrue(client.post("/users", Map.of()).body().contains("send an X-Api-Key header"));
    }

    @Nested
    class NestedClasses {

        @Test
        void shareTheOuterClassesApp(TestApp app, UsersRepository repository) {
            assertSame(app.get(UsersRepository.class), repository);
            assertEquals(200, app.client().get("/users").status());
        }
    }

    /** A repository with no users, to test the empty list without touching the real one. */
    static final class EmptyUsers extends UsersRepository {
        @Override
        public List<User> findAll() {
            return List.of();
        }
    }

    @Test
    void aProviderCanBeReplacedForOneApp() {
        EmptyUsers empty = new EmptyUsers();
        try (TestApp app = TestApp.builder(UsersModule.class).override(UsersRepository.class, empty).start()) {
            assertSame(empty, app.get(UsersRepository.class));
            assertEquals("[]", app.client().get("/users").body());
        }
    }

    @Test
    void anOverrideNothingUsesIsAMistake() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> TestApp.builder(UsersModule.class).override(Runnable.class, () -> { }).start());
        assertEquals("Nothing in UsersModule's modules is Runnable, so the override was never used. Override the"
            + " class listed in a module's providers, or the interface it's injected as.", e.getMessage());
    }
}
