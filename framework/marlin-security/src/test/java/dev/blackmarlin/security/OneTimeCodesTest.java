package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.security.sessions.MovableClock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** One-time codes: used once, short-lived, few tries, hashed, and not resent too often. */
class OneTimeCodesTest {

    private final MovableClock clock = new MovableClock();
    private final InMemoryOneTimeCodeStore store = new InMemoryOneTimeCodeStore();
    private final OneTimeCodes codes = OneTimeCodes.builder(store).clock(clock).build();

    @Test
    void aRightCodeWorksOnce() {
        OneTimeCodes.Issued issued = codes.issue("verify-email", "ada");
        assertTrue(issued.code().matches("\\d{6}"), issued.code());
        assertFalse(issued.toString().contains(issued.code()));
        assertFalse(store.find("verify-email", "ada").orElseThrow().hash().contains(issued.code()));
        assertFalse(codes.verify("verify-email", "bob", issued.code()));
        assertFalse(codes.verify("verify-phone", "ada", issued.code()));
        assertTrue(codes.verify("verify-email", "ada", " " + issued.code().substring(0, 3) + " " + issued.code().substring(3)));
        assertFalse(codes.verify("verify-email", "ada", issued.code()));
    }

    @Test
    void codesExpire() {
        OneTimeCodes.Issued issued = codes.issue("verify-email", "ada");
        clock.advance(Duration.ofMinutes(10));
        assertFalse(codes.verify("verify-email", "ada", issued.code()));
        assertTrue(store.find("verify-email", "ada").isEmpty());
    }

    @Test
    void fiveWrongTriesEndTheCode() {
        OneTimeCodes.Issued issued = codes.issue("sign-in", "ada");
        String wrong = issued.code().equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 5; i++) {
            assertFalse(codes.verify("sign-in", "ada", wrong));
        }
        assertFalse(codes.verify("sign-in", "ada", issued.code()));
    }

    @Test
    void issuingAgainReplacesTheCodeButNotTooSoon() {
        OneTimeCodes.Issued first = codes.issue("sign-in", "ada");
        HttpStatusException early = assertThrows(HttpStatusException.class, () -> codes.issue("sign-in", "ada"));
        assertEquals(429, early.status());
        assertTrue(early.getMessage().contains("Wait 30 seconds"), early.getMessage());
        clock.advance(Duration.ofSeconds(30));
        OneTimeCodes.Issued second = codes.issue("sign-in", "ada");
        if (!first.code().equals(second.code())) {
            assertFalse(codes.verify("sign-in", "ada", first.code()));
        }
        assertTrue(codes.verify("sign-in", "ada", second.code()));
    }

    @Test
    void settingsAreChecked() {
        IllegalArgumentException length = assertThrows(IllegalArgumentException.class, () -> OneTimeCodes.builder(store).length(4));
        assertTrue(length.getMessage().contains("Use 6 to 10 digits"), length.getMessage());
        assertEquals(8, OneTimeCodes.builder(store).length(8).build().issue("x", "ada").code().length());
    }
}
