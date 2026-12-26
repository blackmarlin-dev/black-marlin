package com.example.shelf.hello.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class HelloControllerTest {

    @Test
    void greets(TestClient client) {
        var response = client.get("/hello?name=Marlin");
        assertEquals(200, response.status());
        assertEquals("Hello, Marlin!", response.json(HelloController.Greeting.class).message());
    }

    @Test
    void greetsByName(TestClient client) {
        var response = client.get("/hello/Ada");
        assertEquals(200, response.status());
        assertEquals("Hello, Ada!", response.json(HelloController.Greeting.class).message());
    }
}
