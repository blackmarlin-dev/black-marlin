package dev.blackmarlin.mail;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An email ready to send: rendered from an {@link Email} by {@link Mailer#render}. Transports send
 * it, queued emails are stored as it, and tests read it from {@link MemoryTransport}.
 *
 * @param id          its Message-ID without the brackets, such as {@code 0b9c…@example.com}; the
 *                    same on every attempt, so a receiver can tell a retry from a new email
 * @param from        the sender
 * @param to          the recipients
 * @param cc          the copied recipients
 * @param bcc         the hidden recipients, left out of the headers
 * @param replyTo     where replies go, if not to {@code from}
 * @param subject     the subject
 * @param html        the HTML body, or null
 * @param text        the plain-text body, or null; made from the HTML when only that was given
 * @param attachments the attached files and inline images
 * @param headers     extra headers, such as {@code List-Unsubscribe}
 * @param createdAt   when it was rendered: its Date header
 */
public record MailMessage(String id, Address from, List<Address> to, List<Address> cc, List<Address> bcc, List<Address> replyTo,
                          String subject, String html, String text, List<Attachment> attachments, Map<String, String> headers,
                          Instant createdAt) {

    private static final Pattern HREF = Pattern.compile("(?i)<a\\s[^>]*?href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");

    public MailMessage {
        to = List.copyOf(to);
        cc = List.copyOf(cc);
        bcc = List.copyOf(bcc);
        replyTo = List.copyOf(replyTo);
        attachments = List.copyOf(attachments);
        headers = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    /** Everyone it goes to: {@code to}, {@code cc} and {@code bcc}. */
    public List<Address> recipients() {
        List<Address> all = new ArrayList<>(to);
        all.addAll(cc);
        all.addAll(bcc);
        return all;
    }

    /** Whether it goes to {@code email}, as to, cc or bcc. */
    public boolean sentTo(String email) {
        return recipients().stream().anyMatch(a -> a.email().equalsIgnoreCase(email.strip()));
    }

    /**
     * The links in the HTML, in order, such as a verification link a test follows:
     * {@code mail.links().getFirst()}.
     */
    public List<String> links() {
        if (html == null) {
            return List.of();
        }
        List<String> links = new ArrayList<>();
        Matcher m = HREF.matcher(html);
        while (m.find()) {
            String href = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            links.add(HtmlText.decode(href));
        }
        return links;
    }

    /** The first link that contains {@code text}. */
    public java.util.Optional<String> link(String text) {
        return links().stream().filter(l -> l.contains(text)).findFirst();
    }

    /** The attachments and inline images together, in bytes, with the bodies. */
    public long size() {
        long size = (html == null ? 0 : html.length()) + (text == null ? 0 : text.length());
        for (Attachment a : attachments) {
            size += a.size();
        }
        return size;
    }
}
