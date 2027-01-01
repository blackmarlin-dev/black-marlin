package dev.blackmarlin.notifications;

import java.net.URI;
import java.util.Objects;

/**
 * What a notification says: a title, and optionally a body, a link to open and an image. Each
 * channel shows as much as it can.
 *
 * <pre>{@code
 * Content.of("Your order 1042 is on its way").body("Sent with DHL.").link(tracking)
 * }</pre>
 */
public record Content(String title, String body, URI link, URI image) {

    public Content {
        Objects.requireNonNull(title, "A notification needs a title: Content.of(\"...\").");
        if (title.isBlank()) {
            throw new IllegalArgumentException("A notification's title is blank: give Content.of(...) the words the account sees.");
        }
    }

    /** Content with only a title. */
    public static Content of(String title) {
        return new Content(title, null, null, null);
    }

    /** The same content with a body under the title. */
    public Content body(String body) {
        return new Content(title, body, link, image);
    }

    /** The same content with a link the notification opens. */
    public Content link(URI link) {
        return new Content(title, body, link, image);
    }

    /** The same content with a link the notification opens, such as {@code /orders/1042}. */
    public Content link(String link) {
        return link(URI.create(link));
    }

    /** The same content with an image, where the channel shows one. */
    public Content image(URI image) {
        return new Content(title, body, link, image);
    }
}
