package dev.blackmarlin.mail;

import java.util.regex.Pattern;

/**
 * A file sent with an email: attached, or shown inside the HTML when it has a content id.
 *
 * @param filename    the name the reader sees, such as {@code invoice-1042.pdf}
 * @param contentType its type, such as {@code application/pdf}
 * @param content     the bytes
 * @param contentId   for inline images, the id the HTML refers to as {@code <img src="cid:logo">};
 *                    null for attachments
 */
public record Attachment(String filename, String contentType, byte[] content, String contentId) {

    private static final Pattern TYPE = Pattern.compile("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+(\\s*;.*)?");
    private static final Pattern CONTENT_ID = Pattern.compile("[A-Za-z0-9._@+-]{1,200}");

    public Attachment {
        if (filename == null || filename.isBlank() || filename.chars().anyMatch(Character::isISOControl)
            || filename.contains("/") || filename.contains("\\")) {
            throw new IllegalArgumentException("'" + filename + "' isn't an attachment's file name. Use a name without folders or"
                + " line breaks, such as invoice-1042.pdf.");
        }
        if (contentType == null || !TYPE.matcher(contentType).matches() || contentType.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Attachment " + filename + " has content type '" + contentType + "'. Use a type"
                + " such as application/pdf or image/png.");
        }
        if (content == null) {
            throw new IllegalArgumentException("Attachment " + filename + " has no content.");
        }
        if (contentId != null && !CONTENT_ID.matcher(contentId).matches()) {
            throw new IllegalArgumentException("'" + contentId + "' isn't a content id. Use letters, digits and . _ @ + -,"
                + " such as logo, and refer to it as <img src=\"cid:logo\">.");
        }
    }

    /** Whether the HTML shows it, rather than it being attached. */
    public boolean inline() {
        return contentId != null;
    }

    /** Its size in bytes. */
    public int size() {
        return content.length;
    }
}
