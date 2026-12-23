package dev.blackmarlin.core.client;

/**
 * A yes or no about the caller, with where it came from (ADR 0059). {@link #UNKNOWN} when
 * nothing says: false, from no source.
 *
 * @param value  the answer
 * @param source where it came from, or null when unknown
 */
public record Flag(boolean value, Source source) {

    /** Nothing says. */
    public static final Flag UNKNOWN = new Flag(false, null);

    public static Flag observed(boolean value) {
        return new Flag(value, Source.OBSERVED);
    }

    public static Flag lookedUp(boolean value) {
        return new Flag(value, Source.LOOKED_UP);
    }

    public static Flag attested(boolean value) {
        return new Flag(value, Source.ATTESTED);
    }

    public static Flag declared(boolean value) {
        return new Flag(value, Source.DECLARED);
    }

    /** Whether anything says. */
    public boolean known() {
        return source != null;
    }

    /** Whether the answer is yes and the client couldn't have made it up: observed, looked up or attested. */
    public boolean confirmed() {
        return value && source != null && source != Source.DECLARED;
    }
}
