package dev.blackmarlin.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.Totp;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.oauth2.app.OAuth2TestModule;
import dev.blackmarlin.testing.StubOidcProvider;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Sign-in with providers over HTTP, against a stub OIDC provider and a stub of GitHub's API. */
class OAuth2SignInHttpTest {

    private static final String API = "http://api.test";
    private static final String LANDING = "https://app.test/signed-in";
    private static final String PASSWORD = "correct horse battery";

    private static StubOidcProvider idp;
    private static StubServer github;
    private static TestApp app;
    private static TestClient client;
    private static Accounts accounts;

    @BeforeAll
    static void start() {
        idp = StubOidcProvider.start();
        github = StubServer.start();
        app = TestApp.builder(OAuth2TestModule.class)
            .property("marlin.oauth2.base-url", API)
            .property("marlin.oauth2.redirect-to", LANDING)
            .property("marlin.oauth2.allowed-redirects", "com.acme.app:/oauth")
            .property("marlin.oauth2.providers.acme.issuer-uri", idp.issuer())
            .property("marlin.oauth2.providers.acme.client-id", "acme-web")
            .property("marlin.oauth2.providers.acme.client-secret", "acme-secret")
            .property("marlin.oauth2.providers.github.client-id", "gh-id")
            .property("marlin.oauth2.providers.github.client-secret", "gh-secret")
            .property("marlin.oauth2.providers.github.authorization-uri", github.url() + "/login/oauth/authorize")
            .property("marlin.oauth2.providers.github.token-uri", github.url() + "/login/oauth/access_token")
            .property("marlin.oauth2.providers.github.user-uri", github.url() + "/user")
            .start();
        client = app.client();
        accounts = app.get(Accounts.class);
    }

    @AfterAll
    static void stop() {
        app.close();
        idp.close();
        github.close();
    }

    /** A started sign-in: the provider's page and the flow cookie. */
    private record Flow(String location, String cookie) {
    }

    private static Flow begin(String path) {
        TestResponse started = client.get(path);
        assertEquals(302, started.status(), started.body());
        String cookie = started.header("Set-Cookie").orElseThrow().split(";")[0];
        return new Flow(started.header("Location").orElseThrow(), cookie);
    }

    /** The browser follows the provider's redirect back to the API, with the flow cookie. */
    private static TestResponse land(Flow flow, String callbackUrl) {
        assertTrue(callbackUrl.startsWith(API + "/auth/oauth2/"), callbackUrl);
        return client.withHeader("Cookie", flow.cookie()).get(callbackUrl.substring(API.length()));
    }

    private static String signIn(String start, StubOidcProvider.User user) {
        Flow flow = begin(start);
        TestResponse landed = land(flow, idp.approve(flow.location(), user));
        assertEquals(302, landed.status(), landed.body());
        return landed.header("Location").orElseThrow();
    }

    private static Map<String, String> params(String url) {
        Map<String, String> params = new LinkedHashMap<>();
        String query = URI.create(url).getRawQuery();
        for (String pair : query == null ? new String[0] : query.split("&")) {
            String[] kv = pair.split("=", 2);
            params.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return params;
    }

    private static Map<?, ?> claims(String accessToken) {
        return (Map<?, ?>) Json.parse(new String(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), StandardCharsets.UTF_8));
    }

    private static TestClient bearer(String accessToken) {
        return client.withHeader("Authorization", "Bearer " + accessToken);
    }

    private static String tokensFor(StubOidcProvider.User user) {
        String landed = signIn("/auth/oauth2/acme?mode=code&return_to=com.acme.app:/oauth", user);
        TestResponse tokens = client.post("/auth/oauth2/token", Map.of("code", params(landed).get("code")));
        assertEquals(200, tokens.status(), tokens.body());
        return (String) tokens.json(Map.class).get("accessToken");
    }

    @Test
    void aFirstSignInCreatesAnAccountWithoutAPasswordAndStartsASession() {
        Flow flow = begin("/auth/oauth2/acme");
        assertTrue(flow.location().startsWith(idp.issuer() + "/authorize?"), flow.location());
        Map<String, String> asked = params(flow.location());
        assertEquals("S256", asked.get("code_challenge_method"));
        assertEquals(API + "/auth/oauth2/acme/callback", asked.get("redirect_uri"));
        assertEquals("openid email profile", asked.get("scope"));
        assertTrue(flow.cookie().startsWith("__Host-oauth2="), flow.cookie());
        assertFalse(flow.cookie().contains(asked.get("state")), "the cookie is encrypted");

        TestResponse landed = land(flow, idp.approve(flow.location(), idp.user("ada-1").email("ada@example.com").name("Ada")));
        assertEquals(302, landed.status(), landed.body());
        assertEquals(LANDING, landed.header("Location").orElseThrow());
        List<String> cookies = landed.headers().entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Set-Cookie"))
            .flatMap(e -> e.getValue().stream()).toList();
        assertTrue(cookies.stream().anyMatch(c -> c.startsWith("__Host-session=")), cookies.toString());
        assertTrue(cookies.stream().anyMatch(c -> c.startsWith("__Host-oauth2=;")), "the flow cookie is cleared: " + cookies);
        Map<String, String> exchanged = idp.tokenRequests().getLast();
        assertEquals("acme-secret", exchanged.get("client_secret"));
        assertTrue(exchanged.containsKey("code_verifier"));

        Account ada = accounts.findByEmail("ada@example.com").orElseThrow();
        assertFalse(accounts.hasPassword(ada));
        assertThrows(HttpStatusException.class, () -> accounts.signIn("ada@example.com", "!none"));
        assertEquals(LANDING, signIn("/auth/oauth2/acme", idp.user("ada-1").email("ada@example.com")));
        assertEquals(ada.id(), accounts.findByEmail("ada@example.com").orElseThrow().id(), "the same account again");

        // Without the flow cookie, as from another browser, the callback is refused.
        assertEquals(LANDING + "?error=sign_in_failed", land(new Flow(flow.location(), "x=y"),
            idp.approve(flow.location(), idp.user("ada-1"))).header("Location").orElseThrow());
    }

    @Test
    void appsOnAnotherOriginGetAOneTimeCodeForTokens() {
        String landed = signIn("/auth/oauth2/acme?mode=code&return_to=com.acme.app:/oauth",
            idp.user("cy-1").email("cy@example.com"));
        assertTrue(landed.startsWith("com.acme.app:/oauth?code="), landed);
        Map<String, String> code = Map.of("code", params(landed).get("code"));

        TestResponse tokens = client.post("/auth/oauth2/token", code);
        assertEquals(200, tokens.status(), tokens.body());
        Map<?, ?> claims = claims((String) tokens.json(Map.class).get("accessToken"));
        assertEquals(List.of("fed"), claims.get("amr"));
        assertEquals(accounts.findByEmail("cy@example.com").orElseThrow().id(), claims.get("sub"));
        assertEquals(400, client.post("/auth/oauth2/token", code).status(), "a code works once");
    }

    @Test
    void anExistingAccountIsLinkedFromTheAccountNotByEmail() {
        accounts.register("bo@example.com", PASSWORD);
        StubOidcProvider.User bo = idp.user("bo-1").email("bo@example.com");
        assertEquals(LANDING + "?error=account_exists", signIn("/auth/oauth2/acme", bo));

        String token = ((Accounts.Tokens) accounts.signIn("bo@example.com", PASSWORD)).accessToken();
        TestResponse link = bearer(token).post("/auth/me/identities/acme", null);
        assertEquals(200, link.status(), link.body());
        String url = (String) link.json(Map.class).get("url");
        assertTrue(url.startsWith(API + "/auth/oauth2/acme?link="), url);
        assertEquals(LANDING + "?linked=acme", signIn(url.substring(API.length()), bo));
        assertEquals(400, client.get(url.substring(API.length())).status(), "a link address works once");

        assertEquals(LANDING, signIn("/auth/oauth2/acme", bo));
        List<?> identities = bearer(token).get("/auth/me/identities").json(List.class);
        assertEquals(1, identities.size());
        assertEquals("acme", ((Map<?, ?>) identities.getFirst()).get("provider"));
        assertEquals("bo@example.com", ((Map<?, ?>) identities.getFirst()).get("email"));

        // Bo has a password, so the provider can go.
        assertEquals(204, bearer(token).delete("/auth/me/identities/acme").status());
        assertEquals(404, bearer(token).delete("/auth/me/identities/acme").status());
    }

    @Test
    void anIdentityLinkedToAnotherAccountIsNotMoved() {
        tokensFor(idp.user("dee-1").email("dee@example.com"));
        accounts.register("eve@example.com", PASSWORD);
        String eve = ((Accounts.Tokens) accounts.signIn("eve@example.com", PASSWORD)).accessToken();
        String url = (String) bearer(eve).post("/auth/me/identities/acme", null).json(Map.class).get("url");
        assertEquals(LANDING + "?error=identity_taken", signIn(url.substring(API.length()), idp.user("dee-1")));
    }

    @Test
    void theOnlyWayIntoAnAccountCannotBeUnlinked() {
        String token = tokensFor(idp.user("fay-1").email("fay@example.com"));
        TestResponse refused = bearer(token).delete("/auth/me/identities/acme");
        assertEquals(409, refused.status(), refused.body());
        assertTrue(refused.body().contains("Set a password or link another provider"), refused.body());
    }

    @Test
    void unverifiedEmailsAreNotUsed() {
        assertEquals(LANDING + "?error=no_verified_email",
            signIn("/auth/oauth2/acme", idp.user("gus-1").unverifiedEmail("gus@example.com")));
        assertTrue(accounts.findByEmail("gus@example.com").isEmpty());
    }

    @Test
    void aWrongStateNonceOrAudienceIsRefused() {
        Flow flow = begin("/auth/oauth2/acme");
        String callback = idp.approve(flow.location(), idp.user("hal-1").email("hal@example.com"));
        String forged = callback.replaceAll("state=[^&]+", "state=forged");
        assertEquals(LANDING + "?error=sign_in_failed", land(flow, forged).header("Location").orElseThrow());

        StubOidcProvider.User replayed = idp.user("hal-1").email("hal@example.com").claim("nonce", "from-another-sign-in");
        assertEquals(LANDING + "?error=sign_in_failed", signIn("/auth/oauth2/acme", replayed));
        StubOidcProvider.User otherClient = idp.user("hal-1").email("hal@example.com").claim("aud", "another-app");
        assertEquals(LANDING + "?error=sign_in_failed", signIn("/auth/oauth2/acme", otherClient));
        assertTrue(accounts.findByEmail("hal@example.com").isEmpty());

        Flow declined = begin("/auth/oauth2/acme");
        assertEquals(LANDING + "?error=access_denied", land(declined, idp.deny(declined.location())).header("Location").orElseThrow());
    }

    @Test
    void returnAddressesAreChecked() {
        for (String bad : List.of("https://evil.test/", "https://app.test.evil.test/signed-in", "https://app.test/other",
            "//evil.test/", "https://app.test@evil.test/signed-in", "https://app.test/signed-in/../other")) {
            TestResponse refused = client.get("/auth/oauth2/acme?return_to=" + java.net.URLEncoder.encode(bad, StandardCharsets.UTF_8));
            assertEquals(400, refused.status(), bad + ": " + refused.body());
        }
        for (String good : List.of("https://app.test/signed-in/welcome", "/account", "com.acme.app:/oauth")) {
            assertEquals(302, client.get("/auth/oauth2/acme?return_to=" + java.net.URLEncoder.encode(good, StandardCharsets.UTF_8)).status(), good);
        }
        assertEquals(404, client.get("/auth/oauth2/nobody").status());
        assertEquals(Map.of("providers", List.of("acme", "github")), client.get("/auth/oauth2").json(Map.class));
    }

    @Test
    void anAccountWithASecondFactorIsAskedForItAfterTheProvider() {
        tokensFor(idp.user("ida-1").email("ida@example.com"));
        Account ida = accounts.findByEmail("ida@example.com").orElseThrow();
        String secret = accounts.mfa().startTotp(ida.id()).secret();
        accounts.mfa().confirmTotp(ida.id(), Totp.code(secret, Instant.now()));

        Map<String, String> landed = params(signIn("/auth/oauth2/acme", idp.user("ida-1")));
        assertEquals("totp,recovery", landed.get("methods"));
        assertThrows(HttpStatusException.class, () -> accounts.completeSignIn(landed.get("second_factor"), "totp", "000000"),
            "a session challenge isn't a token one");

        // Apps that exchange a code get the challenge instead of tokens.
        String exchanged = signIn("/auth/oauth2/acme?mode=code&return_to=com.acme.app:/oauth", idp.user("ida-1"));
        Map<?, ?> required = client.post("/auth/oauth2/token", Map.of("code", params(exchanged).get("code"))).json(Map.class);
        assertFalse(required.containsKey("accessToken"), required.toString());
        Accounts.Tokens tokens = accounts.completeSignIn((String) required.get("challenge"), "totp",
            Totp.code(secret, Instant.now().plusSeconds(30)));
        assertEquals(List.of("fed", "otp", "mfa"), claims(tokens.accessToken()).get("amr"), "the first factor was the provider");
    }

    @Test
    void gitHubSignsInThroughItsApi() {
        github.on("POST", "/login/oauth/access_token").reply(200, Map.of("access_token", "gho_test", "token_type", "bearer"));
        github.on("GET", "/user").reply(200, Map.of("id", 4242, "login", "octo", "name", "Octo Cat"));
        github.on("GET", "/user/emails").reply(200, List.of(
            Map.of("email", "old@example.com", "primary", false, "verified", true),
            Map.of("email", "octo@example.com", "primary", true, "verified", true)));

        Flow flow = begin("/auth/oauth2/github");
        assertTrue(flow.location().startsWith(github.url() + "/login/oauth/authorize?"), flow.location());
        Map<String, String> asked = params(flow.location());
        assertEquals("read:user user:email", asked.get("scope"));
        TestResponse landed = land(flow, API + "/auth/oauth2/github/callback?code=gh-code&state=" + asked.get("state"));
        assertEquals(LANDING, landed.header("Location").orElseThrow());
        assertTrue(accounts.findByEmail("octo@example.com").isPresent());
        assertEquals("Bearer gho_test", github.lastRequest().headers().get("Authorization").getFirst());
    }
}
