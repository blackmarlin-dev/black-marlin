package dev.blackmarlin.admin;

import java.util.Objects;

/**
 * Something staff can do to a row from its detail, such as resolving a chat report. The page
 * shows it as a button, asks for a reason when {@code reason} is true, and posts to
 * {@code /admin/api/<screen>/{id}/<name>} with the session's CSRF token.
 *
 * @param name        its path segment, such as {@code dismiss}: lower case letters, digits and hyphens
 * @param label       the button's text, such as "Dismiss"
 * @param destructive whether it removes or hides something, so the page asks staff to confirm
 * @param reason      whether staff must say why, up to 500 characters
 */
public record AdminAction(String name, String label, boolean destructive, boolean reason) {

    /** The longest reason staff can give. */
    public static final int REASON_MAX = 500;

    public AdminAction {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(label, "label");
        if (!name.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
            throw new IllegalArgumentException("The admin action '" + name + "' isn't a path segment. Name it with lower"
                + " case letters, digits and hyphens, such as \"delete-message\".");
        }
    }
}
