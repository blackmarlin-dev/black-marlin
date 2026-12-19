package dev.blackmarlin.accounts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** RFC 6238's SHA-1 test vectors, base32, and the window around now. */
class TotpTest {

    private static final byte[] SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test
    void matchesTheRfcTestVectors() {
        long[] times = {59, 1111111109, 1111111111, 1234567890, 2000000000, 20000000000L};
        String[] codes = {"94287082", "07081804", "14050471", "89005924", "69279037", "65353130"};
        for (int i = 0; i < times.length; i++) {
            assertEquals(codes[i], Totp.code(SECRET, Totp.step(Instant.ofEpochSecond(times[i])), 8), "at " + times[i]);
        }
    }

    @Test
    void base32RoundTrips() {
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", Totp.base32(SECRET));
        assertArrayEquals(SECRET, Totp.fromBase32("gezd gnbv gy3t qojq gezd gnbv gy3t qojq"));
    }

    @Test
    void acceptsOneStepEitherSideOnceAndNothingElse() {
        Instant now = Instant.ofEpochSecond(1_700_000_000);
        long step = Totp.step(now);
        String previous = Totp.code(SECRET, step - 1, 6);
        String next = Totp.code(SECRET, step + 1, 6);
        assertEquals(step - 1, Totp.matchingStep(SECRET, previous, now, 0));
        assertEquals(step + 1, Totp.matchingStep(SECRET, " " + next + " ", now, 0));
        assertEquals(-1, Totp.matchingStep(SECRET, previous, now, step - 1), "already used");
        assertEquals(-1, Totp.matchingStep(SECRET, Totp.code(SECRET, step + 2, 6), now, 0));
        assertEquals(-1, Totp.matchingStep(SECRET, "12345", now, 0));
    }

    @Test
    void theUriIsWhatAuthenticatorAppsRead() {
        assertEquals("otpauth://totp/Acme%20Bank:ada%40example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Acme%20Bank"
            + "&algorithm=SHA1&digits=6&period=30", Totp.uri("Acme Bank", "ada@example.com", SECRET));
    }
}
