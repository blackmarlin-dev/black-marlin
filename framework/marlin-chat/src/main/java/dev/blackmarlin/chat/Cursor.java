package dev.blackmarlin.chat;

import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * Where a sync starts: everything written in transaction {@code since} or later. While a sync
 * pages through more messages than fit in one answer, it also carries the horizon it will end on
 * and the last message sent, so every page reads from the same {@code since}.
 *
 * <p>Postgres hands out transaction ids in order, but transactions commit in any order. A cursor
 * that only said "after the last change I saw" could skip a message whose transaction started
 * earlier and committed later. So a finished sync's cursor is the oldest transaction that was
 * still running when it began: everything before it had finished and was read. Writes from that
 * transaction on can come again in the next sync, which is why clients keep one message per id.
 *
 * @param since the first transaction to read
 * @param horizon while paging, the {@code since} of the cursor the last page gives
 * @param after while paging, the last message given
 */
record Cursor(String since, String horizon, Position after) {

    /** A message's place in a sync's order. */
    record Position(String transaction, UUID conversationId, long seq) {
    }

    String encode() {
        String text = after == null ? "1:" + since
            : "1:" + since + ":" + horizon + ":" + after.transaction() + ":" + after.conversationId() + ":" + after.seq();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.US_ASCII));
    }

    static Cursor decode(String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII).split(":");
            if (parts[0].equals("1") && parts.length == 2) {
                return new Cursor(transaction(parts[1]), null, null);
            }
            if (parts[0].equals("1") && parts.length == 6) {
                return new Cursor(transaction(parts[1]), transaction(parts[2]),
                    new Position(transaction(parts[3]), UUID.fromString(parts[4]), Long.parseLong(parts[5])));
            }
        } catch (IllegalArgumentException e) {
            // Falls through to the same answer as an unknown version.
        }
        throw HttpStatusException.badRequest("The sync cursor isn't one this app gave. Send the cursor from the last sync,"
            + " or sync without one to get every conversation and a new cursor.");
    }

    private static String transaction(String text) {
        Long.parseUnsignedLong(text);
        return text;
    }
}
