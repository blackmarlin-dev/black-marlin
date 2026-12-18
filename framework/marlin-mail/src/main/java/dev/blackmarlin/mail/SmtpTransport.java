package dev.blackmarlin.mail;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import jakarta.activation.DataHandler;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimePart;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.UnsupportedEncodingException;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.eclipse.angus.mail.util.MailConnectException;

/**
 * Sends emails to an SMTP server: your provider's (Amazon SES, SendGrid, Postmark, Resend,
 * Mailgun, Google Workspace...) or a local one such as Mailpit. Settings, under
 * {@code marlin.mail.smtp}:
 *
 * <pre>
 * marlin:
 *   mail:
 *     smtp:
 *       host: ${SMTP_HOST:}
 *       port: ${SMTP_PORT:587}
 *       username: ${SMTP_USERNAME:}
 *       password: ${SMTP_PASSWORD:}
 *       security: starttls     # starttls (port 587), tls (port 465) or none (local servers only)
 *       timeout: 10s
 * </pre>
 *
 * <p>Each email opens its own connection. The server's certificate is checked against its host
 * name. A server that answers 5xx (no such mailbox, sender not allowed) fails the email for good;
 * other failures, such as timeouts and 4xx answers, can be retried.
 */
public final class SmtpTransport implements MailTransport {

    /** How the connection is protected. */
    public enum Security {
        /** Plain connection upgraded with STARTTLS, which the server must offer; usually port 587. */
        STARTTLS,
        /** TLS from the first byte; usually port 465. */
        TLS,
        /** No encryption: for a mail server on the same machine or network, such as Mailpit in development. */
        NONE
    }

    /**
     * Where and how to connect.
     *
     * @param host     the server
     * @param port     its port
     * @param username the user to sign in as, or null to send without signing in
     * @param password the password or API key
     * @param security how the connection is protected
     * @param timeout  how long connecting, and each answer, may take
     */
    public record Settings(String host, int port, String username, String password, Security security, Duration timeout) {

        public Settings {
            if (host == null || host.isBlank()) {
                throw new ConfigException("SMTP needs a host: set marlin.mail.smtp.host (SMTP_HOST), such as smtp.example.com.");
            }
            if (port < 1 || port > 65535) {
                throw new ConfigException("marlin.mail.smtp.port is a port from 1 to 65535, not " + port + ".");
            }
            if (username != null && username.isBlank()) {
                username = null;
            }
        }

        /** {@code host}:587 with STARTTLS. */
        public static Settings of(String host, String username, String password) {
            return new Settings(host, 587, username, password, Security.STARTTLS, Duration.ofSeconds(10));
        }
    }

    /** The settings and the mail session built from them, swapped together when credentials rotate. */
    private record State(Settings settings, Session session) {
    }

    private volatile State state;

    public SmtpTransport(Settings settings) {
        this.state = new State(settings, session(settings));
    }

    private static Session session(Settings settings) {
        Properties p = new Properties();
        p.put("mail.smtp.host", settings.host());
        p.put("mail.smtp.port", String.valueOf(settings.port()));
        String millis = String.valueOf(settings.timeout().toMillis());
        p.put("mail.smtp.connectiontimeout", millis);
        p.put("mail.smtp.timeout", millis);
        p.put("mail.smtp.writetimeout", millis);
        p.put("mail.smtp.auth", String.valueOf(settings.username() != null));
        switch (settings.security()) {
            case STARTTLS -> {
                p.put("mail.smtp.starttls.enable", "true");
                p.put("mail.smtp.starttls.required", "true");
                p.put("mail.smtp.ssl.checkserveridentity", "true");
            }
            case TLS -> {
                p.put("mail.smtp.ssl.enable", "true");
                p.put("mail.smtp.ssl.checkserveridentity", "true");
            }
            case NONE -> {
            }
        }
        return Session.getInstance(p);
    }

    /**
     * The settings under {@code marlin.mail.smtp}.
     *
     * @throws ConfigException when the host is missing or a value isn't valid
     */
    public static SmtpTransport fromConfig(Config config) {
        String prefix = "marlin.mail.smtp.";
        String text = config.getString(prefix + "security", "starttls").strip().toLowerCase(Locale.ROOT);
        Security security = switch (text) {
            case "starttls" -> Security.STARTTLS;
            case "tls", "ssl" -> Security.TLS;
            case "none" -> Security.NONE;
            default -> throw new ConfigException("marlin.mail.smtp.security is '" + text + "'. Use starttls (port 587), tls"
                + " (port 465) or none (a local server such as Mailpit).");
        };
        int defaultPort = switch (security) {
            case STARTTLS -> 587;
            case TLS -> 465;
            case NONE -> 25;
        };
        String port = config.getString(prefix + "port", "");
        int number;
        try {
            number = port.isBlank() ? defaultPort : Integer.parseInt(port.strip());
        } catch (NumberFormatException e) {
            throw new ConfigException("marlin.mail.smtp.port is '" + port + "'. Use a number, such as 587.");
        }
        SmtpTransport transport = new SmtpTransport(new Settings(config.getString(prefix + "host", ""), number,
            config.getString(prefix + "username", ""), config.getString(prefix + "password", ""), security,
            config.getDuration(prefix + "timeout", Duration.ofSeconds(10))));
        config.watch(java.util.List.of(prefix + "username", prefix + "password"), transport.rotation(prefix));
        return transport;
    }

    /**
     * Takes a rotated username or password: a reload first signs in to the server with them, and
     * fails without changing anything if it refuses. Emails sent after that use them.
     */
    private dev.blackmarlin.core.config.ConfigChange rotation(String prefix) {
        return new dev.blackmarlin.core.config.ConfigChange() {
            @Override
            public void check(Config fresh) throws MessagingException {
                Settings next = next(fresh);
                Transport probe = session(next).getTransport("smtp");
                try {
                    probe.connect(next.host(), next.port(), next.username(), next.password());
                } catch (AuthenticationFailedException e) {
                    throw new MessagingException("the SMTP server at " + next.host() + ":" + next.port() + " refused them. Set"
                        + " the username and password your provider shows now", e);
                } finally {
                    probe.close();
                }
            }

            @Override
            public void apply(Config fresh) {
                Settings next = next(fresh);
                state = new State(next, session(next));
            }

            private Settings next(Config fresh) {
                Settings now = state.settings();
                return new Settings(now.host(), now.port(), fresh.getString(prefix + "username", ""),
                    fresh.getString(prefix + "password", ""), now.security(), now.timeout());
            }
        };
    }

    @Override
    public String describe() {
        return "smtp://" + state.settings().host() + ":" + state.settings().port() + " (" + state.settings().security().name().toLowerCase(Locale.ROOT) + ")";
    }

    public Settings settings() {
        return state.settings();
    }

    @Override
    public void send(MailMessage message) {
        MimeMessage mime;
        try {
            mime = mime(message);
        } catch (MessagingException | UnsupportedEncodingException e) {
            throw new MailException("Couldn't build email \"" + message.subject() + "\": " + e.getMessage(), true, e);
        }
        Transport transport = null;
        try {
            transport = state.session().getTransport("smtp");
            transport.connect(state.settings().host(), state.settings().port(), state.settings().username(), state.settings().password());
            transport.sendMessage(mime, mime.getAllRecipients());
        } catch (MessagingException e) {
            throw failure(message, e);
        } finally {
            if (transport != null) {
                try {
                    transport.close();
                } catch (MessagingException ignored) {
                    // Sent, or already failed: a failed QUIT changes neither.
                }
            }
        }
    }

    // ---------------------------------------------------------------- building

    private MimeMessage mime(MailMessage m) throws MessagingException, UnsupportedEncodingException {
        String id = "<" + m.id() + ">";
        MimeMessage mime = new MimeMessage(state.session()) {
            @Override
            protected void updateMessageID() throws MessagingException {
                setHeader("Message-ID", id);
            }
        };
        mime.setFrom(internet(m.from()));
        mime.setRecipients(RecipientType.TO, internet(m.to()));
        mime.setRecipients(RecipientType.CC, internet(m.cc()));
        mime.setRecipients(RecipientType.BCC, internet(m.bcc()));
        if (!m.replyTo().isEmpty()) {
            mime.setReplyTo(internet(m.replyTo()));
        }
        mime.setSubject(m.subject(), "UTF-8");
        mime.setSentDate(Date.from(m.createdAt()));
        for (var h : m.headers().entrySet()) {
            mime.setHeader(h.getKey(), MimeUtility.fold(h.getKey().length() + 2, MimeUtility.encodeText(h.getValue(), "UTF-8", null)));
        }

        content(mime, m);
        mime.saveChanges();
        return mime;
    }

    /**
     * The body: attachments around the related part, inline images around the alternatives, and
     * text and HTML as alternatives with the HTML last (preferred). Each layer only when needed.
     */
    private static void content(MimePart target, MailMessage m) throws MessagingException {
        boolean related = m.html() != null && m.attachments().stream().anyMatch(Attachment::inline);
        List<Attachment> inline = related ? m.attachments().stream().filter(Attachment::inline).toList() : List.of();
        List<Attachment> attached = related ? m.attachments().stream().filter(a -> !a.inline()).toList() : m.attachments();
        if (attached.isEmpty()) {
            related(target, m, inline);
            return;
        }
        MimeMultipart mixed = new MimeMultipart("mixed");
        MimeBodyPart first = new MimeBodyPart();
        related(first, m, inline);
        mixed.addBodyPart(first);
        for (Attachment a : attached) {
            mixed.addBodyPart(part(a));
        }
        target.setContent(mixed);
    }

    private static void related(MimePart target, MailMessage m, List<Attachment> inline) throws MessagingException {
        if (inline.isEmpty()) {
            alternatives(target, m);
            return;
        }
        MimeMultipart related = new MimeMultipart("related");
        MimeBodyPart first = new MimeBodyPart();
        alternatives(first, m);
        related.addBodyPart(first);
        for (Attachment a : inline) {
            related.addBodyPart(part(a));
        }
        target.setContent(related);
    }

    private static void alternatives(MimePart target, MailMessage m) throws MessagingException {
        if (m.html() == null) {
            target.setText(m.text() == null ? "" : m.text(), "UTF-8");
            return;
        }
        if (m.text() == null) {
            target.setText(m.html(), "UTF-8", "html");
            return;
        }
        MimeBodyPart text = new MimeBodyPart();
        text.setText(m.text(), "UTF-8");
        MimeBodyPart html = new MimeBodyPart();
        html.setText(m.html(), "UTF-8", "html");
        MimeMultipart alternative = new MimeMultipart("alternative");
        alternative.addBodyPart(text);
        alternative.addBodyPart(html);
        target.setContent(alternative);
    }

    private static MimeBodyPart part(Attachment a) throws MessagingException {
        MimeBodyPart part = new MimeBodyPart();
        part.setDataHandler(new DataHandler(new ByteArrayDataSource(a.content(), a.contentType())));
        part.setFileName(a.filename());
        if (a.inline()) {
            part.setContentID("<" + a.contentId() + ">");
            part.setDisposition(Part.INLINE);
        } else {
            part.setDisposition(Part.ATTACHMENT);
        }
        return part;
    }

    private static InternetAddress internet(Address a) throws UnsupportedEncodingException {
        return new InternetAddress(a.email(), a.name(), "UTF-8");
    }

    private static InternetAddress[] internet(List<Address> list) throws UnsupportedEncodingException {
        InternetAddress[] out = new InternetAddress[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = internet(list.get(i));
        }
        return out;
    }

    // ---------------------------------------------------------------- failures

    private MailException failure(MailMessage m, MessagingException e) {
        String what = "Email \"" + m.subject() + "\" wasn't sent: ";
        String where = state.settings().host() + ":" + state.settings().port();
        if (e instanceof MailConnectException) {
            return new MailException(what + "couldn't connect to the SMTP server at " + where + " (" + cause(e) + "). Check"
                + " marlin.mail.smtp.host and port, and that the server is up.", false, e);
        }
        if (e instanceof AuthenticationFailedException) {
            return new MailException(what + "the SMTP server at " + where + " refused the username and password. Check"
                + " marlin.mail.smtp.username and password (SMTP_USERNAME, SMTP_PASSWORD).", false, e);
        }
        for (Exception x = e; x != null; x = x instanceof MessagingException me ? me.getNextException() : null) {
            if (x instanceof SMTPAddressFailedException a) {
                return answered(what + "the SMTP server refused recipient " + a.getAddress() + ": ", a.getReturnCode(), a.getMessage(), e);
            }
            if (x instanceof SMTPSenderFailedException s) {
                return answered(what + "the SMTP server refused sender " + s.getAddress() + " (marlin.mail.from, or the email's"
                    + " from): ", s.getReturnCode(), s.getMessage(), e);
            }
            if (x instanceof SMTPSendFailedException s) {
                return answered(what + "the SMTP server refused it: ", s.getReturnCode(), s.getMessage(), e);
            }
        }
        String text = String.valueOf(e.getMessage());
        if (text.contains("STARTTLS")) {
            return new MailException(what + "the SMTP server at " + where + " doesn't offer STARTTLS, which marlin.mail.smtp.security"
                + " starttls requires. Use port 465 with security tls, or none only for a server on your own machine or network.",
                false, e);
        }
        if (e instanceof SendFailedException) {
            return new MailException(what + text, true, e);
        }
        return new MailException(what + text + " (SMTP server " + where + ")", false, e);
    }

    private static MailException answered(String what, int code, String reply, MessagingException e) {
        boolean permanent = code >= 500 && code < 600;
        return new MailException(what + reply.strip() + (permanent ? " It won't be retried." : " It can be retried."), permanent, e);
    }

    private static String cause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }
}
