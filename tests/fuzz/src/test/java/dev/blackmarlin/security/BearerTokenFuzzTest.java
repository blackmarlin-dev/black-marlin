package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

import com.code_intelligence.jazzer.junit.FuzzTest;
import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;

/**
 * Fuzzes bearer tokens (ADR 0044): every {@code Authorization: Bearer <token>} value reaches
 * {@link JwtAuthenticator#verify} through {@code Jwt.parse}, so any string must end in a 401
 * naming what's wrong with the token. The test secret is never used to sign anything here, so
 * no input can verify; a token that gets through, or any other exception, is a finding.
 */
class BearerTokenFuzzTest {

    private static final JwtAuthenticator AUTHENTICATOR = JwtAuthenticator.builder()
        .secret("fuzz-test-secret-that-signs-nothing-0123456789")
        .build();

    @FuzzTest(maxDuration = "30s")
    void bearerTokens(byte[] token) {
        String compact = new String(token, StandardCharsets.UTF_8);
        try {
            AUTHENTICATOR.verify(compact);
            fail("a token verified against a secret that signed nothing: " + compact);
        } catch (HttpStatusException refused) {
            assertEquals(401, refused.status(), "a refused token must answer 401");
            assertNotNull(refused.getMessage());
            assertFalse(refused.getMessage().isBlank(), "an empty error message");
        }
    }
}
