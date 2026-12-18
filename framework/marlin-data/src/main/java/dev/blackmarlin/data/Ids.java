package dev.blackmarlin.data;

import java.security.SecureRandom;
import java.util.UUID;

/** Ids for new rows. */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    /**
     * A version 7 UUID (RFC 9562): the time in milliseconds, then random bits. New rows sort
     * after older ones, so the primary key index grows at its end instead of everywhere.
     *
     * @return a new UUID
     */
    public static UUID uuidV7() {
        long millis = System.currentTimeMillis();
        byte[] random = new byte[10];
        RANDOM.nextBytes(random);
        long high = (millis << 16) | 0x7000L | ((random[0] & 0x0FL) << 8) | (random[1] & 0xFFL);
        long low = 0x8000_0000_0000_0000L | ((random[2] & 0x3FL) << 56);
        for (int i = 3; i < 10; i++) {
            low |= (random[i] & 0xFFL) << (8 * (9 - i));
        }
        return new UUID(high, low);
    }
}
