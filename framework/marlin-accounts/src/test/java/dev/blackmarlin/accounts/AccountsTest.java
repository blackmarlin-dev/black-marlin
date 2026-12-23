package dev.blackmarlin.accounts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.ValidationException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.security.PasswordHasher;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Accounts on the in-memory store, with a clock the tests move. */
class AccountsTest {

    private static final String SECRET = "test-only-secret-not-for-production-0123456789";

    private final TestClock clock = new TestClock();
    private final InMemoryAccountStore store = new InMemoryAccountStore();
    private final Accounts accounts = Accounts.builder(store, store).secret(SECRET).clock(clock).build();

    @Test
    void registersWithANormalisedEmailAndSignsIn() {
        Account ada = accounts.register("  Ada@Example.COM ", "correct horse battery");
        assertEquals("ada@example.com", ada.email());
        assertTrue(ada.passwordHash().startsWith("$argon2id$"));
        assertTrue(!ada.toString().contains("argon2"), "toString hides the hash");

        Accounts.Tokens tokens = (Accounts.Tokens) accounts.signIn("ADA@example.com", "correct horse battery");
        assertEquals("Bearer", tokens.tokenType());
        assertEquals(900, tokens.expiresIn());
        Map<String, Object> claims = claims(tokens.accessToken());
        assertEquals(ada.id(), claims.get("sub"));
        assertEquals("ada@example.com", claims.get("email"));
        assertEquals(clock.instant().plus(Duration.ofMinutes(15)).getEpochSecond(), ((Number) claims.get("exp")).longValue());
        assertTrue(!tokens.toString().contains(tokens.refreshToken()), "toString hides the tokens");
    }

    @Test
    void tokensCarryTheAudienceAndIssuerTheAppsAuthenticatorChecks() {
        dev.blackmarlin.core.config.Config config = dev.blackmarlin.core.config.Config.load(new String[] {
            "--auth.jwt-secret=" + SECRET, "--auth.audience=orders-api", "--auth.issuer=https://orders.example.com"});
        Accounts withAudience = Accounts.builder(store, store).fromConfig(config).clock(clock).build();
        withAudience.register("ada@example.com", "correct horse battery");
        Accounts.Tokens tokens = (Accounts.Tokens) withAudience.signIn("ada@example.com", "correct horse battery");
        Map<String, Object> claims = claims(tokens.accessToken());
        assertEquals("orders-api", claims.get("aud"));
        assertEquals("https://orders.example.com", claims.get("iss"));
        // The app's own JwtAuthenticator, built from the same settings, accepts them.
        dev.blackmarlin.security.JwtAuthenticator jwt = dev.blackmarlin.security.JwtAuthenticator.builder().fromConfig(config, "auth")
            .clock(clock).build();
        assertEquals(claims.get("sub"), jwt.verify(tokens.accessToken()).get("sub"));
    }

    @Test
    void refusesBadEmailsWeakPasswordsAndDuplicates() {
        ValidationException e = assertThrows(ValidationException.class, () -> accounts.register("not-an-email", "short"));
        assertEquals(2, e.violations().size(), e.violations().toString());
        accounts.register("ada@example.com", "correct horse battery");
        assertStatus(409, "already exists", () -> accounts.register("ADA@example.com", "another password"));
    }

    @Test
    void aWrongEmailAndAWrongPasswordGetTheSameAnswer() {
        accounts.register("ada@example.com", "correct horse battery");
        assertStatus(401, "Wrong email or password.", () -> accounts.signIn("ada@example.com", "wrong password"));
        assertStatus(401, "Wrong email or password.", () -> accounts.signIn("bob@example.com", "wrong password"));
    }

    @Test
    void locksSignInAfterFiveWrongPasswords() {
        accounts.register("ada@example.com", "correct horse battery");
        for (int i = 0; i < 4; i++) {
            assertStatus(401, "Wrong email or password.", () -> accounts.signIn("ada@example.com", "wrong"));
        }
        accounts.signIn("ada@example.com", "correct horse battery");          // success resets the count
        for (int i = 0; i < 5; i++) {
            assertStatus(401, "Wrong email or password.", () -> accounts.signIn("ada@example.com", "wrong"));
        }
        assertStatus(429, "Try again in 15 minutes", () -> accounts.signIn("ada@example.com", "correct horse battery"));
        clock.advance(Duration.ofMinutes(14));
        assertStatus(429, "Try again in 1 minute.", () -> accounts.signIn("ada@example.com", "correct horse battery"));
        clock.advance(Duration.ofMinutes(1));
        accounts.signIn("ada@example.com", "correct horse battery");
    }

    @Test
    void eachRefreshReplacesTheToken() {
        accounts.register("ada@example.com", "correct horse battery");
        Accounts.Tokens first = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        Accounts.Tokens second = accounts.refresh(first.refreshToken());
        assertNotEquals(first.refreshToken(), second.refreshToken());
        Accounts.Tokens third = accounts.refresh(second.refreshToken());
        assertNotEquals(second.refreshToken(), third.refreshToken());
    }

    @Test
    void reusingAReplacedTokenRevokesTheWholeSignIn() {
        accounts.register("ada@example.com", "correct horse battery");
        Accounts.Tokens stolen = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        Accounts.Tokens other = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");      // another device
        Accounts.Tokens rotated = accounts.refresh(stolen.refreshToken());

        assertStatus(401, "already used", () -> accounts.refresh(stolen.refreshToken()));
        assertStatus(401, "was revoked", () -> accounts.refresh(rotated.refreshToken()));
        accounts.refresh(other.refreshToken());                                   // other sign-ins keep working
    }

    @Test
    void refreshTokensExpireAndUnknownOnesAreRefused() {
        accounts.register("ada@example.com", "correct horse battery");
        Accounts.Tokens tokens = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        assertStatus(401, "isn't known", () -> accounts.refresh("made-up"));
        assertStatus(401, "isn't known", () -> accounts.refresh(null));
        clock.advance(Duration.ofDays(30));
        assertStatus(401, "expired", () -> accounts.refresh(tokens.refreshToken()));
    }

    @Test
    void signingOutRevokesThatSignInOnly() {
        accounts.register("ada@example.com", "correct horse battery");
        Accounts.Tokens laptop = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        Accounts.Tokens phone = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        accounts.signOut(laptop.refreshToken());
        assertStatus(401, "was revoked", () -> accounts.refresh(laptop.refreshToken()));
        accounts.refresh(phone.refreshToken());
        accounts.signOut("made-up");                                              // ignored
    }

    @Test
    void changingThePasswordSignsOutEverywhere() {
        Account ada = accounts.register("ada@example.com", "correct horse battery");
        Accounts.Tokens tokens = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        assertStatus(401, "current password is wrong", () -> accounts.changePassword(ada.id(), "wrong", "new password 123"));
        assertThrows(ValidationException.class, () -> accounts.changePassword(ada.id(), "correct horse battery", "short"));
        accounts.changePassword(ada.id(), "correct horse battery", "new password 123");
        assertStatus(401, "was revoked", () -> accounts.refresh(tokens.refreshToken()));
        assertStatus(401, "Wrong email or password.", () -> accounts.signIn("ada@example.com", "correct horse battery"));
        accounts.signIn("ada@example.com", "new password 123");
    }

    @Test
    void rolesGoIntoNewAccessTokens() {
        Account ada = accounts.register("ada@example.com", "correct horse battery");
        accounts.setRoles(ada.id(), Set.of("ADMIN", "BILLING"));
        Accounts.Tokens tokens = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        assertEquals(java.util.List.of("ADMIN", "BILLING"), claims(tokens.accessToken()).get("roles"));
        assertThrows(IllegalArgumentException.class, () -> accounts.setRoles(ada.id(), Set.of("TWO WORDS")));
    }

    @Test
    void disabledAccountsCantSignInOrRefresh() {
        Account ada = accounts.register("ada@example.com", "correct horse battery");
        Accounts.Tokens tokens = (Accounts.Tokens) accounts.signIn("ada@example.com", "correct horse battery");
        accounts.setDisabled(ada.id(), true);
        assertStatus(401, "disabled", () -> accounts.signIn("ada@example.com", "correct horse battery"));
        assertStatus(401, "was revoked", () -> accounts.refresh(tokens.refreshToken()));
        accounts.setDisabled(ada.id(), false);
        accounts.signIn("ada@example.com", "correct horse battery");
    }

    @Test
    void reHashesPasswordsMadeWithWeakerSettings() {
        Account ada = accounts.register("ada@example.com", "correct horse battery");
        Accounts stronger = Accounts.builder(store, store).secret(SECRET).clock(clock)
            .hasher(PasswordHasher.argon2id(32768, 2, 1)).build();
        stronger.signIn("ada@example.com", "correct horse battery");
        assertTrue(store.findById(ada.id()).orElseThrow().passwordHash().contains("m=32768"));
    }

    @Test
    void refusesUnsafeSettings() {
        IllegalStateException noSecret = assertThrows(IllegalStateException.class, () -> Accounts.builder(store, store).build());
        assertTrue(noSecret.getMessage().contains("Set JWT_SECRET"), noSecret.getMessage());
        IllegalStateException longTokens = assertThrows(IllegalStateException.class,
            () -> Accounts.builder(store, store).secret(SECRET).accessTokenTtl(Duration.ofDays(1)).build());
        assertTrue(longTokens.getMessage().contains("can't be revoked"), longTokens.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> claims(String jwt) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(jwt.split("\\.")[1]),
            java.nio.charset.StandardCharsets.UTF_8);
        return (Map<String, Object>) Json.parse(payload);
    }

    private static void assertStatus(int status, String message, Executable call) {
        HttpStatusException e = assertThrows(HttpStatusException.class, call);
        assertEquals(status, e.status(), e.getMessage());
        assertTrue(e.getMessage().contains(message), e.getMessage());
    }

    /** Whether an HS256 token's signature was made with this secret. */
    private static boolean signedWith(String token, String secret) throws Exception {
        int dot = token.lastIndexOf('.');
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] expected = mac.doFinal(token.substring(0, dot).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(expected).equals(token.substring(dot + 1));
    }

    @Test
    void aRotatedSecretSignsTheNextTokens(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String two = "rotated-secret-not-for-production-0123456789";
        java.nio.file.Files.createDirectories(dir.resolve("config"));
        java.nio.file.Path yml = dir.resolve("config/application.yml");
        java.nio.file.Files.writeString(yml, "auth:\n  jwt-secret: " + SECRET + "\n");
        var config = dev.blackmarlin.core.config.Config.load(dir, new String[0], Map.of(), AccountsTest.class.getClassLoader());
        var reloader = new dev.blackmarlin.core.config.ConfigReloader(config, new dev.blackmarlin.core.inject.Container());
        Accounts rotating = Accounts.builder(store, store).fromConfig(config).clock(clock).build();
        rotating.register("ada@example.com", "correct horse battery");
        assertTrue(signedWith(((Accounts.Tokens) rotating.signIn("ada@example.com", "correct horse battery")).accessToken(), SECRET));

        java.nio.file.Files.writeString(yml, "auth:\n  jwt-secret: " + two + "\n");
        assertTrue(reloader.reload().applied());
        assertTrue(signedWith(((Accounts.Tokens) rotating.signIn("ada@example.com", "correct horse battery")).accessToken(), two));
    }
}
