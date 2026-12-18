package dev.blackmarlin.mail;

import java.util.regex.Pattern;

/**
 * An email address with an optional display name, such as {@code Ada Lovelace <ada@example.com>}.
 *
 * @param email the address, such as {@code ada@example.com}
 * @param name  the display name, or null
 */
public record Address(String email, String name) {

    /** Local part @ domain, without spaces, brackets, quotes, commas or control characters. */
    private static final Pattern EMAIL = Pattern.compile("[^\\s@<>()\\[\\],;:\"\\\\\\p{Cntrl}]{1,64}@[^\\s@<>()\\[\\],;:\"\\\\\\p{Cntrl}]{1,253}");
    private static final Pattern NAMED = Pattern.compile("\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^<\"]*?))\\s*<([^<>]+)>\\s*");

    public Address {
        if (email == null || !EMAIL.matcher(email).matches() || !validDomain(email.substring(email.indexOf('@') + 1))) {
            throw new IllegalArgumentException("'" + printable(email) + "' isn't an email address. Write it as name@example.com,"
                + " or \"Ada Lovelace <ada@example.com>\" with a name.");
        }
        if (name != null) {
            if (name.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("The name of " + email + " has a line break or control character; remove it.");
            }
            name = name.strip();
            if (name.isEmpty()) {
                name = null;
            }
        }
    }

    /** An address without a name. */
    public static Address of(String email) {
        return new Address(email == null ? null : email.strip(), null);
    }

    /** An address with a display name. */
    public static Address of(String email, String name) {
        return new Address(email == null ? null : email.strip(), name);
    }

    /**
     * Reads {@code ada@example.com}, {@code Ada Lovelace <ada@example.com>} or
     * {@code "Lovelace, Ada" <ada@example.com>}.
     *
     * @throws IllegalArgumentException when it isn't one address
     */
    public static Address parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("An email address can't be null.");
        }
        var named = NAMED.matcher(text);
        if (named.matches()) {
            String name = named.group(1) != null ? named.group(1).replaceAll("\\\\(.)", "$1") : named.group(2);
            return new Address(named.group(3).strip(), name);
        }
        return of(text);
    }

    /** The address as a header shows it: {@code "Ada Lovelace" <ada@example.com>}, or just the address. */
    @Override
    public String toString() {
        if (name == null) {
            return email;
        }
        return "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\" <" + email + ">";
    }

    /** The part after the {@code @}. */
    public String domain() {
        return email.substring(email.lastIndexOf('@') + 1);
    }

    private static boolean validDomain(String domain) {
        if (domain.startsWith(".") || domain.endsWith(".") || domain.contains("..") || domain.startsWith("-")) {
            return false;
        }
        return true;
    }

    private static String printable(String text) {
        return text == null ? "null" : text.replaceAll("\\p{Cntrl}", "?");
    }
}
