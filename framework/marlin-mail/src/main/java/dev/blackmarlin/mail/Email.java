package dev.blackmarlin.mail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An email to send with {@link Mailer}: who it's for, its subject, and its body as HTML, text or a
 * template.
 *
 * <pre>{@code
 * mailer.queue(Email.to(user.email())
 *     .subject("Welcome to Acme")
 *     .template("emails/welcome", Map.of("user", user)));
 *
 * mailer.send(Email.to("Ada Lovelace <ada@example.com>")
 *     .cc("billing@example.com")
 *     .subject("Invoice 1042")
 *     .html("<p>Your invoice is attached.</p>")
 *     .attach("invoice-1042.pdf", pdf, "application/pdf"));
 * }</pre>
 *
 * <p>Without {@link #from}, the email comes from {@code marlin.mail.from}. With HTML and no text,
 * the text version is made from the HTML.
 */
public final class Email {

    private static final Pattern HEADER = Pattern.compile("[!-9;-~]{1,76}");
    /** Headers the mailer writes from the email's fields, so they can't be set by hand. */
    private static final Set<String> RESERVED = Set.of("from", "to", "cc", "bcc", "reply-to", "subject", "date", "message-id",
        "mime-version", "content-type", "content-transfer-encoding", "content-disposition", "content-id", "sender", "return-path");

    final List<Address> to = new ArrayList<>();
    final List<Address> cc = new ArrayList<>();
    final List<Address> bcc = new ArrayList<>();
    final List<Address> replyTo = new ArrayList<>();
    final List<Attachment> attachments = new ArrayList<>();
    final Map<String, String> headers = new LinkedHashMap<>();
    final Map<String, Object> model = new LinkedHashMap<>();
    Address from;
    String subject;
    String html;
    String text;
    String template;

    private Email() {
    }

    /** An email to these addresses, each such as {@code ada@example.com} or {@code Ada Lovelace <ada@example.com>}. */
    public static Email to(String... addresses) {
        return new Email().addTo(addresses);
    }

    /** An email to these addresses. */
    public static Email to(Address... addresses) {
        Email email = new Email();
        email.to.addAll(List.of(addresses));
        return email;
    }

    /** An email to these addresses. */
    public static Email to(List<String> addresses) {
        return new Email().addTo(addresses.toArray(String[]::new));
    }

    /** Adds recipients. */
    public Email addTo(String... addresses) {
        add(to, addresses);
        return this;
    }

    /** Copies the email to these addresses. */
    public Email cc(String... addresses) {
        add(cc, addresses);
        return this;
    }

    /** Sends the email to these addresses too, without showing them to the other recipients. */
    public Email bcc(String... addresses) {
        add(bcc, addresses);
        return this;
    }

    /** The sender, instead of {@code marlin.mail.from}. */
    public Email from(String address) {
        this.from = Address.parse(address);
        return this;
    }

    /** The sender, instead of {@code marlin.mail.from}. */
    public Email from(Address address) {
        this.from = address;
        return this;
    }

    /** Where replies go, instead of the sender. */
    public Email replyTo(String... addresses) {
        add(replyTo, addresses);
        return this;
    }

    /** The subject line. */
    public Email subject(String subject) {
        if (subject != null && (subject.indexOf('\r') >= 0 || subject.indexOf('\n') >= 0)) {
            throw new IllegalArgumentException("A subject is one line; remove the line break from \"" + subject.strip() + "\".");
        }
        this.subject = subject;
        return this;
    }

    /** The HTML body. Without {@link #text}, the text version is made from it. */
    public Email html(String html) {
        this.html = html;
        return this;
    }

    /** The plain-text body: alone, or alongside the HTML for clients that don't show HTML. */
    public Email text(String text) {
        this.text = text;
        return this;
    }

    /**
     * Renders the HTML body from a template, with the app's template engine.
     *
     * @param template the template's path without its extension, such as {@code emails/welcome}
     * @param model    the values it reads, by name
     */
    public Email template(String template, Map<String, ?> model) {
        this.template = template;
        this.model.putAll(model);
        return this;
    }

    /** Renders the HTML body from a template; add its values with {@link #with}. */
    public Email template(String template) {
        this.template = template;
        return this;
    }

    /** A value for the template. */
    public Email with(String name, Object value) {
        this.model.put(name, value);
        return this;
    }

    /** Attaches a file. */
    public Email attach(String filename, byte[] content, String contentType) {
        attachments.add(new Attachment(filename, contentType, content, null));
        return this;
    }

    /** Attaches a file from disk, with its type guessed from its name. */
    public Email attach(Path file) {
        try {
            String name = file.getFileName().toString();
            attachments.add(new Attachment(name, typeOf(file), Files.readAllBytes(file), null));
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't read attachment " + file + ": " + e.getMessage(), e);
        }
    }

    /**
     * Adds an image the HTML shows with {@code <img src="cid:logo">}, rather than one it links to.
     *
     * @param contentId   the id after {@code cid:}
     * @param filename    its file name
     * @param content     its bytes
     * @param contentType its type, such as {@code image/png}
     */
    public Email inline(String contentId, String filename, byte[] content, String contentType) {
        if (contentId == null) {
            throw new IllegalArgumentException("An inline image needs a content id, such as logo for <img src=\"cid:logo\">.");
        }
        attachments.add(new Attachment(filename, contentType, content, contentId));
        return this;
    }

    /**
     * Adds a header, such as {@code List-Unsubscribe}. The headers the email's other methods set,
     * such as From and Subject, can't be set here.
     */
    public Email header(String name, String value) {
        if (name == null || !HEADER.matcher(name).matches()) {
            throw new IllegalArgumentException("'" + name + "' isn't a header name. Use letters, digits and dashes, such as"
                + " List-Unsubscribe.");
        }
        if (RESERVED.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Set " + name + " with the email's own method (to, cc, from, subject...), not as"
                + " a header.");
        }
        if (value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("Header " + name + " needs a value on one line.");
        }
        headers.put(name, value);
        return this;
    }

    private static void add(List<Address> list, String... addresses) {
        for (String a : addresses) {
            list.add(Address.parse(a));
        }
    }

    private static String typeOf(Path file) throws IOException {
        String probed = Files.probeContentType(file);
        if (probed != null) {
            return probed;
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
        return switch (ext) {
            case "pdf" -> "application/pdf";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "svg" -> "image/svg+xml";
            case "webp" -> "image/webp";
            case "txt" -> "text/plain";
            case "csv" -> "text/csv";
            case "html", "htm" -> "text/html";
            case "json" -> "application/json";
            case "ics" -> "text/calendar";
            case "zip" -> "application/zip";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            default -> "application/octet-stream";
        };
    }
}
