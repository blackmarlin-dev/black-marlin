package dev.blackmarlin.testing;

import dev.blackmarlin.core.access.AccessCheck;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.http.Route;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;

/**
 * Checks every protected route of a running app from the outside: a caller without credentials
 * gets 401, and a signed-in caller without the route's roles or permissions gets 403. A route
 * that answers anything else is open to strangers, usually because something earlier in the
 * pipeline answered first.
 *
 * <pre>{@code
 * @MarlinTest(AppModule.class)
 * class AccessTest {
 *     @TestFactory
 *     Stream<DynamicTest> everyProtectedRouteRefusesStrangers(TestApp app) {
 *         return AccessContract.verify(app);
 *     }
 * }
 * }</pre>
 *
 * <p>Path placeholders are filled with {@code x} and no body is sent: the access check runs
 * before binding, so the handler never runs. Rules from {@code @Permission(rule = ...)} need
 * real data, so only their 401 is checked here; test them with {@code client.as(TestUser...)}.
 */
public final class AccessContract {

    private static final String STRANGER = "access-contract-stranger";

    private AccessContract() {
    }

    /** One test per protected route and expected refusal. */
    public static Stream<DynamicTest> verify(TestApp app) {
        List<DynamicTest> tests = new ArrayList<>();
        for (Route route : app.app().routes()) {
            if (route.internal()) {
                continue;
            }
            AccessRule rule = route.middlewares().stream().filter(AccessCheck.class::isInstance).map(AccessCheck.class::cast)
                .map(AccessCheck::rule).findFirst().orElse(null);
            if (rule == null) {
                continue;
            }
            String name = route.method() + " " + route.path();
            String path = route.path().replaceAll("\\{[^/}]+}", "x");
            tests.add(DynamicTest.dynamicTest(name + " answers 401 without credentials", () ->
                expect(401, app.client().anonymous().send(route.method().name(), path, null), name, "a caller without credentials")));
            if (!rule.requirements().isEmpty()) {
                tests.add(DynamicTest.dynamicTest(name + " answers 403 without " + rule.describe(), () ->
                    expect(403, app.client().as(TestUser.of(STRANGER)).send(route.method().name(), path, null), name,
                        "a signed-in caller without " + rule.describe())));
            }
        }
        if (tests.isEmpty()) {
            tests.add(DynamicTest.dynamicTest("every route is public", () -> { }));
        }
        return tests.stream();
    }

    private static void expect(int status, TestResponse response, String route, String caller) {
        if (response.status() != status) {
            throw new AssertionError(route + " answered " + response.status() + " to " + caller + ", not " + status + "."
                + " Check middleware that runs before the access check, such as a global middleware that answers early.\n"
                + response.body());
        }
    }
}
