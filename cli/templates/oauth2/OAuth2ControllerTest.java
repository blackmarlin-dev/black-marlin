package {{basePkg}}.accounts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.StubOidcProvider;
import dev.blackmarlin.testing.TestApp;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Sign-in with a provider, played by StubOidcProvider: it checks PKCE and signs ID tokens like a real one. */
class OAuth2ControllerTest {

    private static final String API = "http://api.test";

    @Test
    void anAppOnAnotherOriginSignsInWithAProvider() {
        try (StubOidcProvider idp = StubOidcProvider.start();
             TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.oauth2.base-url", API)
                 .property("marlin.oauth2.allowed-redirects", "https://app.test/")
                 .property("marlin.oauth2.providers.test.issuer-uri", idp.issuer())
                 .property("marlin.oauth2.providers.test.client-id", "test-client")
                 .property("marlin.oauth2.providers.test.client-secret", "test-secret")
                 .start()) {
            var client = app.client();
            var started = client.get("/auth/oauth2/test?mode=code&return_to=https://app.test/signed-in");
            assertEquals(302, started.status(), started.body());
            var cookie = started.header("Set-Cookie").orElseThrow().split(";")[0];

            // The user approves at the provider, which sends the browser back with a code.
            var callback = idp.approve(started.header("Location").orElseThrow(), idp.user("user-1").email("pat@example.com"));
            var landed = client.withHeader("Cookie", cookie).get(callback.substring(API.length()));
            var location = landed.header("Location").orElseThrow();
            assertTrue(location.startsWith("https://app.test/signed-in?code="), location);

            var tokens = client.post("/auth/oauth2/token", Map.of("code", location.substring(location.indexOf("code=") + 5)));
            assertEquals(200, tokens.status(), tokens.body());
            var me = client.withHeader("Authorization", "Bearer " + tokens.json(Map.class).get("accessToken")).get("/auth/me");
            assertEquals("pat@example.com", me.json(Map.class).get("email"));
        }
    }

    @Test
    void anAccountWithThatEmailIsNotTakenOver() {
        try (StubOidcProvider idp = StubOidcProvider.start();
             TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.oauth2.base-url", API)
                 .property("marlin.oauth2.redirect-to", "https://app.test/signed-in")
                 .property("marlin.oauth2.providers.test.issuer-uri", idp.issuer())
                 .property("marlin.oauth2.providers.test.client-id", "test-client")
                 .property("marlin.oauth2.providers.test.client-secret", "test-secret")
                 .start()) {
            var client = app.client();
            client.post("/auth/register", Map.of("email", "quinn@example.com", "password", "correct horse battery"));
            var started = client.get("/auth/oauth2/test");
            var callback = idp.approve(started.header("Location").orElseThrow(), idp.user("user-2").email("quinn@example.com"));
            var landed = client.withHeader("Cookie", started.header("Set-Cookie").orElseThrow().split(";")[0])
                .get(callback.substring(API.length()));
            // Quinn signs in with the password and links the provider from the account instead.
            assertEquals("https://app.test/signed-in?error=account_exists", landed.header("Location").orElseThrow());
        }
    }
}
