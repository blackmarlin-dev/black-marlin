package dev.blackmarlin.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Provider settings that can't work fail at startup, saying what to set. */
class OAuth2ProviderTest {

    @Test
    void knownProvidersNeedOnlyTheirClient() {
        assertEquals(OAuth2Provider.Kind.OIDC, OAuth2Provider.builder("google").clientId("id").clientSecret("s").build().kind());
        assertEquals(OAuth2Provider.Kind.GITHUB, OAuth2Provider.builder("github").clientId("id").clientSecret("s").build().kind());
        String url = OAuth2Provider.builder("github").clientId("id").clientSecret("s").build()
            .authorizationUrl("https://api.test/cb", "st", "ch", "n");
        assertTrue(url.startsWith("https://github.com/login/oauth/authorize?response_type=code&client_id=id"), url);
    }

    @Test
    void settingsThatCannotWorkAreRefused() {
        assertTrue(assertThrows(IllegalStateException.class, () -> OAuth2Provider.builder("acme").clientId("id")
            .clientSecret("s").build()).getMessage().contains("marlin.oauth2.providers.acme.issuer-uri"));
        assertTrue(assertThrows(IllegalStateException.class, () -> OAuth2Provider.builder("google").clientId("id")
            .build()).getMessage().contains("client-secret"));
        assertTrue(assertThrows(IllegalStateException.class, () -> OAuth2Provider.builder("google").clientId("id")
            .clientSecret("s").scope("email").build()).getMessage().contains("Add openid"));
        assertTrue(assertThrows(IllegalStateException.class, () -> OAuth2Provider.builder("apple").clientId("id")
            .clientSecret("s").build()).getMessage().contains("isn't built yet"));
        assertTrue(assertThrows(IllegalStateException.class, () -> OAuth2Provider.builder("ghe").kind(OAuth2Provider.Kind.GITHUB)
            .tokenUri("https://github.acme.dev/login/oauth/access_token").clientId("id").clientSecret("s").build())
            .getMessage().contains("user-uri"));
        assertThrows(IllegalArgumentException.class, () -> OAuth2Provider.builder("Bad Name"));
    }
}
