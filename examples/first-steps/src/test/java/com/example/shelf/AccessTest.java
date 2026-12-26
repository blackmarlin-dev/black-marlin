package com.example.shelf;

import dev.blackmarlin.testing.AccessContract;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestApp;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Calls every protected route as a stranger: 401 without credentials, 403 without the route's
 * roles or permissions. New routes are covered automatically.
 */
@MarlinTest(AppModule.class)
class AccessTest {

    @TestFactory
    Stream<DynamicTest> everyProtectedRouteRefusesStrangers(TestApp app) {
        return AccessContract.verify(app);
    }
}
