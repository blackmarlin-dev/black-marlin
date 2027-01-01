package dev.blackmarlin.notifications;

import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.MailException;
import dev.blackmarlin.mail.Mailer;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Email through marlin-mail (ADR 0023): the title as the subject, the body and link as the text,
 * or the type's {@code emailTemplate} for the HTML. A digest lists its notifications. Kept apart
 * from {@link Notifications} so apps without marlin-mail never load it.
 */
final class EmailChannel implements NotificationChannel {

    /** SMTP replies that say the mailbox doesn't exist: 5.1.x statuses, and 550/551/553 with words that say so. */
    private static final Pattern NO_MAILBOX = Pattern.compile(
        "\\b5\\.1\\.\\d+\\b|\\b55[013]\\b.*(no such|unknown|does not exist|doesn't exist|not found|invalid recipient|user unknown"
            + "|mailbox unavailable)", Pattern.CASE_INSENSITIVE);

    private final Mailer mailer;
    private final EmailAddresses addresses;

    EmailChannel(Object mailer, EmailAddresses addresses) {
        this.mailer = (Mailer) mailer;
        this.addresses = addresses;
    }

    @Override
    public String send(Outgoing message) {
        if (addresses == null) {
            throw new Skipped("no email address: build Notifications with .emails(account -> ...) to say where emails go");
        }
        String to = addresses.of(message.account()).orElseThrow(() -> new Skipped("no email address for the account"));
        Content content = message.content();
        Email email = Email.to(to).subject(content.title());
        if (!message.digest() && !message.type().emailTemplate().isEmpty()) {
            email.template(message.type().emailTemplate(), Map.of("notification", message.notification(), "content", content,
                "account", message.account()));
        } else {
            StringBuilder text = new StringBuilder(content.body() == null ? content.title() : content.body());
            if (content.link() != null) {
                text.append("\n\n").append(content.link());
            }
            email.text(text.toString());
        }
        try {
            return mailer.send(email);
        } catch (MailException e) {
            if (e.permanent() && e.getMessage() != null && NO_MAILBOX.matcher(e.getMessage()).find()) {
                throw new Bounced(e.getMessage(), e);
            }
            throw new Failed(e.getMessage(), !e.permanent(), e);
        }
    }
}
