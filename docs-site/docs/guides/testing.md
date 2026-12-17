---
title: Testing
---

# Testing

`marlin-testing` starts the app on a free port with the `test` profile:

```java
class UsersControllerTest {

    @Test
    void createsUsers() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var created = app.client()
                .withHeader("X-Api-Key", "test-key")
                .post("/users", Map.of("name", "Grace", "email", "grace@example.com"));

            assertEquals(201, created.status());
            assertEquals("Grace", created.json(User.class).name());
        }
    }
}
```

Put test settings in `application-test.yml`; `port: 0` picks a free port.

Agents are tested with `FakeChatModel`, which scripts model replies and records requests (see
[Agentic](agentic.md)).

Planned: a JUnit extension (`@MarlinTest`) with injection, and Dev Services in tests.
