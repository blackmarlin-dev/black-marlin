package dev.blackmarlin.notifications;

import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.MailException;
import dev.blackmarlin.mail.Mailer;
import java.util.Map;

/**
 * Email through marlin-mail (ADR 0023): the title as the subject, the body and link as the text,
 * or the type's {@code emailTemplate} for the HTML. Kept apart from {@link Notifications} so apps
 * without marlin-mail never load it.
 */
final class EmailChannel implements NotificationChannel {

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
        if (!message.type().emailTemplate().isEmpty()) {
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
            throw new Failed(e.getMessage(), !e.permanent(), e);
        }
    }
}
