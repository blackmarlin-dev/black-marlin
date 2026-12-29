package dev.blackmarlin.chat;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Checks a message's text before it's stored, when it's sent and when it's edited: for spam,
 * banned words or links. Filters run in the order given to {@link Chat.Builder#filter}; one that
 * replaces the text passes the new text on.
 *
 * <pre>{@code
 * Chat.builder(db, sockets).filter(draft -> draft.text().contains("http://")
 *     ? MessageFilter.reject("Links need https.")
 *     : MessageFilter.accept())
 * }</pre>
 */
@FunctionalInterface
public interface MessageFilter {

    /** What the filter decides about a draft. */
    Verdict check(Draft draft);

    /** Stores the text as it is. */
    static Verdict accept() {
        return Accept.INSTANCE;
    }

    /** Stores {@code text} instead, such as with words masked. */
    static Verdict replace(String text) {
        return new Replace(text);
    }

    /** Refuses the message; the sender gets a 400 with {@code reason}, which should say what to change. */
    static Verdict reject(String reason) {
        return new Reject(reason);
    }

    /**
     * A message about to be stored.
     *
     * @param account who's sending or editing it
     * @param conversationId its conversation
     * @param text its text
     * @param mentions the members it mentions
     */
    record Draft(String account, UUID conversationId, String text, List<String> mentions) {
    }

    /** A filter's decision. */
    sealed interface Verdict permits Accept, Replace, Reject {
    }

    /** Keep the text. */
    enum Accept implements Verdict {
        INSTANCE
    }

    /** Store {@code text} instead. */
    record Replace(String text) implements Verdict {
        public Replace {
            Objects.requireNonNull(text, "text");
        }
    }

    /** Refuse it, saying why. */
    record Reject(String reason) implements Verdict {
        public Reject {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
