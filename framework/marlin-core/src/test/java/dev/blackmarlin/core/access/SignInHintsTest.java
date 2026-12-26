package dev.blackmarlin.core.access;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The 401 message lists each way to sign in as one sentence. */
class SignInHintsTest {

    @Test
    void waysToSignInReadAsASentence() {
        assertEquals("send credentials", AccessCheck.listed(List.of()));
        assertEquals("send an X-Api-Key header", AccessCheck.listed(List.of("send an X-Api-Key header")));
        assertEquals("send a token or sign in for a session cookie",
            AccessCheck.listed(List.of("send a token", "sign in for a session cookie")));
        assertEquals("send a token, sign in for a session cookie or send an X-Api-Key header",
            AccessCheck.listed(List.of("send a token", "sign in for a session cookie", "send an X-Api-Key header")));
    }
}
